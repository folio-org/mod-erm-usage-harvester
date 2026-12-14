package org.olf.erm.usage.harvester.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.olf.erm.usage.harvester.worker.WorkerController.DefaultWorkerController;
import static org.olf.erm.usage.harvester.worker.WorkerController.DeferredQueueItem;
import static org.olf.erm.usage.harvester.worker.WorkerController.QueueItem;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.olf.erm.usage.harvester.FetchItem;

/** Tests for {@link WorkerController}. */
@ExtendWith(VertxExtension.class)
class WorkerControllerTest {

  private static final Vertx VERTX = Vertx.vertx();

  private static final List<FetchItem> FETCH_ITEMS =
      List.of(
          new FetchItem("TR", "2025-01-01", "2025-01-31"),
          new FetchItem("DR", "2024-03-01", "2025-03-31"));

  private static final List<QueueItem> QUEUE_ITEMS = QueueItem.createList(FETCH_ITEMS, 2);

  private static final Instant DUE_AT = Instant.parse("2025-02-01T10:30:00Z");

  private static final List<DeferredQueueItem> DEFERRED_ITEMS =
      List.of(
          new DeferredQueueItem(FETCH_ITEMS.getFirst(), 2, DUE_AT),
          new DeferredQueueItem(FETCH_ITEMS.get(1), 2, DUE_AT));

  private DefaultWorkerController controller;

  private final AtomicReference<Optional<String>> stopReason = new AtomicReference<>();

  @BeforeEach
  void beforeTest() {
    stopReason.set(Optional.empty());
    controller = new DefaultWorkerController(VERTX, 2, stopReason::get);
  }

  @Test
  void testStopReasonAsksTheGivenCheck() {
    assertThat(controller.stopReason()).isEmpty();

    stopReason.set(Optional.of("the tenant was disabled"));

    assertThat(controller.stopReason()).contains("the tenant was disabled");
  }

  @Test
  void testEnqueue() {
    controller.enqueue(QUEUE_ITEMS);
    assertThat(controller.getQueue()).as("Check queue size").hasSameSizeAs(QUEUE_ITEMS);
    assertThat(controller.getQueue())
        .as("Check for identical elements")
        .containsExactlyInAnyOrderElementsOf(QUEUE_ITEMS);
  }

  @Test
  void testDisableConcurrency() {
    assertThat(controller.getMaxConcurrency()).as("Check maximum concurrency").isEqualTo(2);
    controller.disableConcurrency();
    assertThat(controller.getMaxConcurrency()).as("Check maximum concurrency").isEqualTo(1);
  }

  @Test
  void testStartQueueWith(VertxTestContext context) throws InterruptedException {
    final List<QueueItem> processed = Collections.synchronizedList(new ArrayList<>());

    controller.enqueue(QUEUE_ITEMS);
    controller.startQueueWith(
        qi -> {
          processed.add(qi);
          if (processed.size() == QUEUE_ITEMS.size()) {
            context.completeNow();
          }
          return Future.succeededFuture();
        });

    assertThat(context.awaitCompletion(2, TimeUnit.SECONDS))
        .as("... all queue items were processed before the timeout")
        .isTrue();
    assertThat(processed).containsExactlyInAnyOrderElementsOf(QUEUE_ITEMS);
  }

  @Test
  void testStartQueueWithRespectsTheConcurrencyLimit() {
    assertConcurrencyLimit(2);
  }

  @Test
  void testStartQueueWithRunsOneAtATimeWhenConcurrencyIsDisabled() {
    controller.disableConcurrency();
    assertConcurrencyLimit(1);
  }

  /** Starts the queue with more items than {@code limit} and completes them one by one. */
  private void assertConcurrencyLimit(final int limit) {
    final var items = fiveQueueItems();
    final List<QueueItem> started = new ArrayList<>();
    final Queue<Promise<Void>> running = new ArrayDeque<>();

    controller.enqueue(items);
    controller.startQueueWith(recordingCallback(started, running));

    assertThat(running).as("... only as many items start as the limit allows").hasSize(limit);
    var completed = 0;
    while (!running.isEmpty()) {
      running.poll().complete();
      completed++;
      assertThat(running)
          .as("... a completed item makes room for the next one, but never more than the limit")
          .hasSize(Math.min(limit, items.size() - completed));
    }
    assertThat(started).as("... all items were started, in order").containsExactlyElementsOf(items);
  }

  @Test
  void testDisableConcurrencyWhileRunningLowersTheLimit() {
    final var items = fiveQueueItems();
    final List<QueueItem> started = new ArrayList<>();
    final Queue<Promise<Void>> running = new ArrayDeque<>();

    controller.enqueue(items);
    controller.startQueueWith(recordingCallback(started, running));
    assertThat(running).as("... two items run before concurrency is disabled").hasSize(2);

    controller.disableConcurrency();
    running.poll().complete();
    assertThat(running)
        .as("... no new item starts while the other one is still running")
        .hasSize(1);

    while (!running.isEmpty()) {
      running.poll().complete();
      assertThat(running)
          .as("... from now on, one item runs at a time")
          .hasSizeLessThanOrEqualTo(1);
    }
    assertThat(started).as("... all items were started, in order").containsExactlyElementsOf(items);
  }

  private static List<QueueItem> fiveQueueItems() {
    return QueueItem.createList(
        IntStream.rangeClosed(1, 5)
            .mapToObj(month -> FetchItem.of("TR", YearMonth.of(2025, month)))
            .toList());
  }

  /**
   * @return a callback that records each started item and returns a future the test completes, so
   *     the test controls exactly how many items are running
   */
  private static Function<QueueItem, Future<Void>> recordingCallback(
      final List<QueueItem> started, final Queue<Promise<Void>> running) {
    return qi -> {
      started.add(qi);
      final Promise<Void> promise = Promise.promise();
      running.add(promise);
      return promise.future();
    };
  }

  @Test
  void testAbortWithThrowable() {
    final var success = new AtomicBoolean(true);
    final var throwable = new AtomicReference<Throwable>(null);

    final var exception = new RuntimeException("Something went wrong");
    controller.abort(exception);
    controller
        .getFinished()
        .future()
        .onSuccess(v -> success.set(true))
        .onFailure(
            t -> {
              success.set(false);
              throwable.set(t);
            });

    assertThat(success.get()).as("Success should be false").isFalse();
    assertThat(throwable.get()).as("The exception should have been forwarded").isSameAs(exception);
    assertThat(controller.isAborted()).as("... the run is aborted").isTrue();
  }

  @Test
  void testIsAborted() {
    assertThat(controller.isAborted()).as("... a new run is not aborted").isFalse();

    controller.end();
    assertThat(controller.isAborted()).as("... ending doesn't abort the run").isFalse();

    controller.abort("Something went wrong");
    assertThat(controller.isAborted()).as("... the run is aborted").isTrue();
  }

  @Test
  void testNoQueueItemIsStartedAfterAbort() {
    final List<QueueItem> processed = Collections.synchronizedList(new ArrayList<>());

    controller.abort("Something went wrong");
    // e.g. items the error handler re-enqueues after the abort cleared the queue
    controller.enqueue(QUEUE_ITEMS);
    controller.startQueueWith(
        qi -> {
          processed.add(qi);
          return Future.succeededFuture();
        });

    assertThat(controller.isAborted()).isTrue();
    assertThat(processed).as("... no queue item was started").isEmpty();
  }

  @Test
  void testAbortWithMessage() {
    final var success = new AtomicBoolean(true);
    final var message = new AtomicReference<String>("");

    controller.abort("Something went wrong");
    controller
        .getFinished()
        .future()
        .onSuccess(v -> success.set(true))
        .onFailure(
            t -> {
              success.set(false);
              message.set(t.getMessage());
            });

    assertThat(success.get()).as("Success should be false").isFalse();
    assertThat(message.get())
        .as("The exception should have been forwarded")
        .isEqualTo("Something went wrong");
  }

  @Test
  void testEnd() {
    controller.enqueue(QUEUE_ITEMS);
    assertThat(controller.getQueue()).as("Check queue size").hasSameSizeAs(QUEUE_ITEMS);

    controller.end();
    assertThat(controller.getQueue()).as("Check queue size").isEmpty();
    assertThat(controller.getFinished().future().succeeded()).as("Check run completed").isTrue();
  }

  @Test
  void testEndAfterAbortDoesNotCompleteTheRun() {
    controller.abort("Something went wrong");

    controller.end();
    assertThat(controller.getFinished().future().failed()).as("... the run stays failed").isTrue();
    assertThat(controller.getFinished().future().cause())
        .as("... with the abort message")
        .hasMessage("Something went wrong");
  }

  @Test
  void testDefer() {
    controller.defer(QUEUE_ITEMS, DUE_AT);

    final var deferred = controller.deferred();
    assertThat(deferred)
        .as("... the items are returned with their retry count and due time")
        .containsExactlyElementsOf(DEFERRED_ITEMS);
    assertThat(controller.getQueue()).as("... deferred items are not queued").isEmpty();
    assertThatThrownBy(deferred::clear)
        .as("... the snapshot is immutable")
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void testDeferredIsASnapshot() {
    controller.defer(QUEUE_ITEMS.subList(0, 1), DUE_AT);
    final var first = controller.deferred();

    controller.defer(QUEUE_ITEMS.subList(1, 2), DUE_AT);

    assertThat(first)
        .as("... an earlier snapshot doesn't see later additions")
        .containsExactly(DEFERRED_ITEMS.getFirst());
    assertThat(controller.deferred())
        .as("... a new snapshot contains all items")
        .containsExactlyElementsOf(DEFERRED_ITEMS);
  }

  @Test
  void testQueueItemCreateList() {
    assertThat(QueueItem.createList(FETCH_ITEMS))
        .as("... the items start with retry count 0")
        .containsExactly(
            QueueItem.of(FETCH_ITEMS.getFirst(), 0), QueueItem.of(FETCH_ITEMS.get(1), 0));
    assertThat(QueueItem.createList(FETCH_ITEMS, 2))
        .as("... the items get the given retry count")
        .containsExactly(
            QueueItem.of(FETCH_ITEMS.getFirst(), 2), QueueItem.of(FETCH_ITEMS.get(1), 2));
  }

  @Test
  void testQueueItemCreateListFromFetchItemBatch() {
    final var batch = new FetchItemBatch(FETCH_ITEMS, 3, DUE_AT);

    assertThat(QueueItem.createList(batch))
        .as("... the items get the retry count of the batch")
        .containsExactly(
            QueueItem.of(FETCH_ITEMS.getFirst(), 3), QueueItem.of(FETCH_ITEMS.get(1), 3));
    assertThat(QueueItem.createList(FetchItemBatch.EMPTY))
        .as("... an empty batch gives no items")
        .isEmpty();
  }

  @Test
  void testDeferredQueueItemOf() {
    assertThat(DeferredQueueItem.of(QUEUE_ITEMS.getFirst(), DUE_AT))
        .as("... item and retry count are taken from the queue item")
        .isEqualTo(DEFERRED_ITEMS.getFirst());
  }
}
