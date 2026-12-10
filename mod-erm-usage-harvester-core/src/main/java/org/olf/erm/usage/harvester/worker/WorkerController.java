package org.olf.erm.usage.harvester.worker;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.olf.erm.usage.harvester.FetchItem;

/**
 * Manages a harvest run of a {@link WorkerVerticle}: its queue, its concurrency and how it ends
 * (completing or aborting). Undeploying the {@link WorkerVerticle} is up to whoever deployed it.
 */
interface WorkerController {

  /**
   * Adds items to the queue
   *
   * @param items the queue items
   */
  void enqueue(List<QueueItem> items);

  /** Disables concurrency */
  void disableConcurrency();

  /**
   * Starts the queue using the callback passed in
   *
   * @param callback the callback to use when a queue item is processed
   */
  void startQueueWith(Function<QueueItem, Future<Void>> callback);

  /**
   * Aborts the run: it fails with {@code cause}, no new downloads are started and results of
   * downloads still running are discarded.
   *
   * @param cause the exception thrown
   */
  void abort(Throwable cause);

  /**
   * Aborts the run like {@link #abort(Throwable)}, the message contains the reason
   *
   * @param message The message explaining why the run was aborted
   */
  void abort(String message);

  /**
   * @return true once the run was aborted; results of downloads completing afterwards are discarded
   */
  boolean isAborted();

  /**
   * Ends the run: clears the queue and completes the run, unless it was aborted. Deferred items are
   * kept. Undeploying the {@link WorkerVerticle} is up to whoever deployed it.
   */
  void end();

  /**
   * Adds items to the list of {@link DeferredQueueItem}s
   *
   * @param items the queue items to retry, with the retry count they get in the retry run
   * @param dueAt the earliest point in time the items may be retried
   */
  void defer(List<QueueItem> items, Instant dueAt);

  /**
   * @return an immutable snapshot of the deferred items, which are retried later in a separate run
   */
  List<DeferredQueueItem> deferred();

  /**
   * @return why the run has to stop, or empty if it may go on
   */
  Optional<String> stopReason();

  final class DefaultWorkerController implements WorkerController {

    private final Vertx vertx;

    private int maxConcurrency;

    private final AtomicInteger currentTasks;

    private final LinkedBlockingQueue<QueueItem> queue;

    private final Promise<Void> finished;

    private final AtomicBoolean aborted;

    private final List<DeferredQueueItem> deferred;

    private final Supplier<Optional<String>> stopReason;

    /**
     * @param vertx the entry point to the Vert.x core
     * @param initialConcurrency the initial concurrency
     * @param stopReason answers {@link #stopReason()}; it may block, so it is only asked on a
     *     worker thread
     */
    DefaultWorkerController(
        final Vertx vertx,
        final int initialConcurrency,
        final Supplier<Optional<String>> stopReason) {
      this.vertx = vertx;
      this.maxConcurrency = initialConcurrency;
      this.stopReason = stopReason;

      this.currentTasks = new AtomicInteger(0);
      this.queue = new LinkedBlockingQueue<>();
      this.finished = Promise.promise();
      this.aborted = new AtomicBoolean(false);
      this.deferred = new ArrayList<>();
    }

    /** {@inheritDoc} */
    @Override
    public void enqueue(final List<QueueItem> items) {
      queue.addAll(items);
    }

    /** {@inheritDoc} */
    @Override
    public void disableConcurrency() {
      this.maxConcurrency = 1;
    }

    /** {@inheritDoc} */
    @Override
    public void startQueueWith(final Function<QueueItem, Future<Void>> callback) {
      for (int i = 1; i <= maxConcurrency; i++) {
        startNextWith(callback);
      }
      setTimerAndEndRunWhenQueueIsEmpty();
    }

    private void setTimerAndEndRunWhenQueueIsEmpty() {
      vertx.setPeriodic(
          5000,
          id -> {
            if (queue.isEmpty() && currentTasks.get() == 0) {
              vertx.cancelTimer(id);
              end();
            }
          });
    }

    private void startNextWith(final Function<QueueItem, Future<Void>> callback) {
      if (aborted.get()) {
        return;
      }

      if (currentTasks.get() < maxConcurrency) {
        final var queueItem = queue.poll();
        if (queueItem != null) {
          currentTasks.incrementAndGet();
          callback
              .apply(queueItem)
              .onComplete(
                  ar -> {
                    currentTasks.decrementAndGet();
                    startNextWith(callback);
                  });
        }
      }
    }

    /** {@inheritDoc} */
    @Override
    public void abort(final Throwable cause) {
      aborted.set(true);
      end();
      finished.tryFail(cause);
    }

    /** {@inheritDoc} */
    @Override
    public void abort(final String message) {
      aborted.set(true);
      end();
      finished.tryFail(message);
    }

    /** {@inheritDoc} */
    @Override
    public boolean isAborted() {
      return aborted.get();
    }

    /** {@inheritDoc} */
    @Override
    public void end() {
      queue.clear();
      if (!isAborted()) {
        finished.tryComplete();
      }
    }

    // defer() runs on the Vert.x context and deferred() on the Quartz thread: synchronized makes
    // them thread-safe.

    /** {@inheritDoc} */
    @Override
    public synchronized void defer(final List<QueueItem> items, final Instant dueAt) {
      items.forEach(item -> deferred.add(DeferredQueueItem.of(item, dueAt)));
    }

    /** {@inheritDoc} */
    @Override
    public synchronized List<DeferredQueueItem> deferred() {
      return List.copyOf(deferred);
    }

    /** {@inheritDoc} */
    @Override
    public Optional<String> stopReason() {
      return stopReason.get();
    }

    /**
     * @return the "finished" promise to determine whether everything is done or not. Not part of
     *     the interface, since the interface consumers don't need it.
     */
    Promise<Void> getFinished() {
      return finished;
    }

    /**
     * @return the queue this controller manages. Only used for tests! Not part of the interface,
     *     since the interface consumers don't need it.
     */
    LinkedBlockingQueue<QueueItem> getQueue() {
      return this.queue;
    }

    /**
     * @return the current maximum number of concurrent tasks allowed. Only used for tests! Not part
     *     of the interface, since the interface consumers don't need it.
     */
    int getMaxConcurrency() {
      return this.maxConcurrency;
    }
  }

  /**
   * Item to be put to the queue
   *
   * @param item the fetch item
   * @param retryCount how many retries to fetch the item
   */
  record QueueItem(FetchItem item, int retryCount) {

    /**
     * @param itemList the list of fetch items
     * @param retryCount how many retries are allowed
     * @return the list of queue items
     */
    static List<QueueItem> createList(final List<FetchItem> itemList, final int retryCount) {
      return itemList.stream().map(item -> new QueueItem(item, retryCount)).toList();
    }

    /**
     * @param itemBatch the fetch item batch
     * @return the list of queue items
     */
    static List<QueueItem> createList(final FetchItemBatch itemBatch) {
      return createList(itemBatch.items(), itemBatch.retryCount());
    }

    /**
     * @param itemList the list of fetch items
     * @return the list of queue items, initialized with {@code retryCount = 0}
     */
    static List<QueueItem> createList(final List<FetchItem> itemList) {
      return createList(itemList, 0);
    }

    /**
     * @param item the fetch item
     * @param retryCount the retry count
     */
    static QueueItem of(final FetchItem item, final int retryCount) {
      return new QueueItem(item, retryCount);
    }
  }

  /**
   * A deferred item: it is retried later, in a separate retry run.
   *
   * @param item the fetch item
   * @param retryCount the retry count
   * @param dueAt when the retry is due
   */
  record DeferredQueueItem(FetchItem item, int retryCount, Instant dueAt) {

    /**
     * @param queueItem the queue item to defer
     * @param dueAt when the deferred queue item is due
     */
    static DeferredQueueItem of(final QueueItem queueItem, final Instant dueAt) {
      return new DeferredQueueItem(queueItem.item(), queueItem.retryCount(), dueAt);
    }
  }
}
