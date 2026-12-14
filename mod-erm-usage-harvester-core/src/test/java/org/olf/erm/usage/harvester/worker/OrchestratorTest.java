package org.olf.erm.usage.harvester.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.olf.erm.usage.harvester.worker.WorkerController.QueueItem;

import com.google.common.io.Resources;
import io.vertx.core.Future;
import io.vertx.core.json.Json;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.test.appender.ListAppender;
import org.folio.rest.jaxrs.model.CounterReport;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.client.ExtCounterReportsClient;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.RetryLater;
import org.olf.erm.usage.harvester.endpoints.ServiceEndpoint;

/** Test class for {@link Orchestrator} */
class OrchestratorTest {

  /**
   * We only use one month time spans here, to avoid {@link Downloader#collapse(List)} being called.
   */
  private static final List<FetchItem> FETCH_LIST =
      List.of(
          new FetchItem("PR", "2026-02-01", "2026-02-28"),
          new FetchItem("DR", "2025-11-01", "2025-11-30"),
          new FetchItem("TR", "2025-01-01", "2025-01-31"),
          new FetchItem("IR", "2024-04-01", "2024-04-30"));

  private static UsageDataProvider usageDataProvider;

  private static LoggerContext logCtx;

  private static final String LOGGER_NAME = Orchestrator.class.getName();

  private TestWorkerController controller;

  private ListAppender listAppender;

  private Level previousLevel;

  @BeforeAll
  static void setup() throws IOException {
    usageDataProvider =
        Json.decodeValue(
            Resources.toString(
                Resources.getResource("__files/usage-data-provider.json"), StandardCharsets.UTF_8),
            UsageDataProvider.class);

    logCtx = new LoggerContext("Tenant ID", usageDataProvider.getLabel());
  }

  @BeforeEach
  void beforeTest() {
    controller = new TestWorkerController();

    listAppender = new ListAppender("orchestratorTest");
    listAppender.start();
    coreLogger().addAppender(listAppender);
    previousLevel = coreLogger().getLevel();
    Configurator.setLevel(LOGGER_NAME, Level.INFO);
  }

  @AfterEach
  void afterTest() {
    coreLogger().removeAppender(listAppender);
    listAppender.stop();
    Configurator.setLevel(LOGGER_NAME, previousLevel);
  }

  private static Future<List<QueueItem>> queueItems(final List<FetchItem> fetchItems) {
    return Future.succeededFuture(QueueItem.createList(fetchItems, 0));
  }

  private Downloader configureDownloader(final ExtCounterReportsClient counterReportsClient) {
    return new Downloader(
        counterReportsClient, usageDataProvider, null, logCtx, (t, qi) -> Collections.emptyList());
  }

  @Test
  void testStartWithSuccessAndNonEmptyFetchList() {
    final var counterReportsClient = new TestCounterReportsClient(FETCH_LIST);
    final var downloader = configureDownloader(counterReportsClient);
    final var uploader = new Uploader(counterReportsClient, controller::abort, logCtx);
    final var orchestrator = new Orchestrator(downloader, uploader, controller, logCtx);

    orchestrator.startWith(queueItems(FETCH_LIST));

    assertThat(controller.queueItems)
        .as("... we got the correct number of items in the queue")
        .hasSameSizeAs(FETCH_LIST);
    assertThat(controller.queueItems)
        .as("... the items keep their retry count")
        .extracting(QueueItem::retryCount)
        .containsOnly(0);
    assertThat(controller.startQueueWithWasCalled).as("... the queue was started").isTrue();
    assertThat(controller.endWasCalled).as("... the run was not ended").isFalse();
    assertThat(controller.abortThrowable).isNull();
  }

  @Test
  void testStartWithSuccessAndEmptyFetchList() {
    final var counterReportsClient = new TestCounterReportsClient(Collections.emptyList());
    final var downloader = configureDownloader(counterReportsClient);
    final var uploader = new Uploader(counterReportsClient, controller::abort, logCtx);
    final var orchestrator = new Orchestrator(downloader, uploader, controller, logCtx);

    orchestrator.startWith(queueItems(List.of()));

    assertThat(controller.queueItems)
        .as("... we got the correct number of items in the queue")
        .isEmpty();
    assertThat(controller.startQueueWithWasCalled).as("... the queue was not started").isFalse();
    assertThat(controller.endWasCalled).as("... the run was ended").isTrue();
    assertThat(controller.abortThrowable).isNull();
  }

  @Test
  void testStartWithFailure() {
    final var counterReportsClient = new TestCounterReportsClient(null);
    final var downloader = configureDownloader(counterReportsClient);
    final var uploader = new Uploader(counterReportsClient, controller::abort, logCtx);
    final var orchestrator = new Orchestrator(downloader, uploader, controller, logCtx);

    orchestrator.startWith(Future.failedFuture(new IllegalStateException("loading failed")));

    assertThat(controller.queueItems)
        .as("... we got the correct number of items in the queue")
        .isEmpty();
    assertThat(controller.startQueueWithWasCalled).as("... the queue was not started").isFalse();
    assertThat(controller.abortThrowable).as("... the whole thing was aborted").isNotNull();
  }

  @Test
  void testStopRequestedAbortsTheRunBeforeTheNextDownload() {
    final var counterReportsClient = new TestCounterReportsClient(FETCH_LIST);
    final var recordingEndpoint = new RecordingServiceEndpoint();
    final var downloads = recordingEndpoint.begins;
    final var downloader =
        new Downloader(
            counterReportsClient,
            usageDataProvider,
            recordingEndpoint,
            logCtx,
            (t, qi) -> Collections.emptyList());
    final var uploader = new Uploader(counterReportsClient, controller::abort, logCtx);
    final var orchestrator = new Orchestrator(downloader, uploader, controller, logCtx);
    orchestrator.startWith(queueItems(FETCH_LIST));

    controller.queueCallback.apply(controller.queueItems.get(0));
    controller.stopReason = Optional.of("the tenant was disabled");
    final var dispatched = controller.queueCallback.apply(controller.queueItems.get(1));

    assertThat(downloads)
        .as("... only the item before the stop was downloaded")
        .containsExactly(FETCH_LIST.getFirst().begin());
    assertThat(dispatched.succeeded()).isTrue();
    assertThat(controller.abortThrowable)
        .as("... the run was aborted because of the stop, the message says why and where")
        .isInstanceOf(WorkerVerticle.WorkerStoppedException.class)
        .hasMessage(
            "Stopped before downloading " + FETCH_LIST.get(1) + ": the tenant was disabled");
  }

  @Test
  void testFailingStopLookupFailsTheDispatchInsteadOfThrowing() {
    final var counterReportsClient = new TestCounterReportsClient(FETCH_LIST);
    final var recordingEndpoint = new RecordingServiceEndpoint();
    final var downloader =
        new Downloader(
            counterReportsClient,
            usageDataProvider,
            recordingEndpoint,
            logCtx,
            (t, qi) -> Collections.emptyList());
    final var failure = new IllegalStateException("job store not reachable");
    controller.stopRequestedFailure = failure;

    // A throw escaping from the dispatch would leave its slot taken, and the run would never end
    final var dispatch = dispatchFirstItemWith(downloader, counterReportsClient);

    assertThat(dispatch.dispatched().failed())
        .as("... the failing lookup fails the dispatch instead of throwing")
        .isTrue();
    assertThat(dispatch.dispatched().cause()).isSameAs(failure);
    assertThat(recordingEndpoint.begins).as("... the item was not downloaded").isEmpty();
    assertThat(controller.isAborted()).as("... the run goes on").isFalse();
    assertFailureLogged(dispatch.queueItem(), failure);
  }

  @Test
  void testReportsOfDownloadCompletingAfterAbortAreNotUploaded() {
    final var counterReportsClient = new TestCounterReportsClient(FETCH_LIST);
    final var downloader =
        new Downloader(
            counterReportsClient,
            usageDataProvider,
            new SingleReportServiceEndpoint(),
            logCtx,
            (t, qi) -> Collections.emptyList());
    final var uploader = new Uploader(counterReportsClient, controller::abort, logCtx);
    final var orchestrator = new Orchestrator(downloader, uploader, controller, logCtx);
    orchestrator.startWith(queueItems(FETCH_LIST));

    controller.abort("aborted while the download was running");
    final var dispatched = controller.queueCallback.apply(controller.queueItems.getFirst());

    assertThat(dispatched.succeeded())
        .as("... the downloaded report was discarded instead of uploaded")
        .isTrue();
  }

  @Test
  void testDispatchFailureOfErrorHandlerIsLogged() {
    final var counterReportsClient = new TestCounterReportsClient(FETCH_LIST);
    final var downloader =
        new Downloader(
            counterReportsClient,
            usageDataProvider,
            new FailingServiceEndpoint(),
            logCtx,
            (t, qi) -> {
              new RetryLater(null, 1, Duration.ZERO, "invalid result");
              return Collections.emptyList();
            });
    final var dispatch = dispatchFirstItemWith(downloader, counterReportsClient);

    assertThat(dispatch.dispatched().failed()).as("... the dispatch failed").isTrue();
    assertThat(dispatch.dispatched().cause())
        .as("... with the exception of the invalid result")
        .isInstanceOf(NullPointerException.class)
        .hasMessage("items cannot be null");
    assertFailureLogged(dispatch.queueItem(), dispatch.dispatched().cause());
  }

  @Test
  void testSynchronousThrowIsHandledAsFailedFetch() {
    final var handled = new ArrayList<Throwable>();
    final var counterReportsClient = new TestCounterReportsClient(FETCH_LIST);
    final var downloader =
        new Downloader(
            counterReportsClient,
            usageDataProvider,
            new ThrowingServiceEndpoint(),
            logCtx,
            (t, qi) -> {
              handled.add(t);
              return Collections.emptyList();
            });
    final var dispatch = dispatchFirstItemWith(downloader, counterReportsClient);

    assertThat(dispatch.dispatched().succeeded())
        .as("... the synchronous throw does not fail the dispatch")
        .isTrue();
    assertThat(handled)
        .as("... the error handler got the thrown exception")
        .singleElement()
        .isInstanceOfSatisfying(
            IllegalStateException.class, t -> assertThat(t).hasMessage("thrown synchronously"));
  }

  private Dispatch dispatchFirstItemWith(
      final Downloader downloader, final TestCounterReportsClient counterReportsClient) {
    final var uploader = new Uploader(counterReportsClient, controller::abort, logCtx);
    final var orchestrator = new Orchestrator(downloader, uploader, controller, logCtx);
    orchestrator.startWith(queueItems(FETCH_LIST));

    final var queueItem = controller.queueItems.getFirst();
    return new Dispatch(queueItem, controller.queueCallback.apply(queueItem));
  }

  private void assertFailureLogged(final QueueItem queueItem, final Throwable cause) {
    assertThat(listAppender.getEvents())
        .as("... the failure is logged once as an error, with the queue item and the exception")
        .filteredOn(event -> event.getLevel() == Level.ERROR)
        .singleElement()
        .satisfies(
            event -> {
              assertThat(event.getMessage().getFormattedMessage())
                  .contains("Failed to process " + queueItem)
                  .contains(cause.getMessage());
              assertThat(event.getThrown()).isSameAs(cause);
            });
  }

  private static Logger coreLogger() {
    return (Logger) LogManager.getLogger(LOGGER_NAME);
  }

  private record Dispatch(QueueItem queueItem, Future<Void> dispatched) {}

  /** Records the begin date of every download and returns no reports. */
  private static class RecordingServiceEndpoint implements ServiceEndpoint {

    private final List<String> begins = new ArrayList<>();

    @Override
    public Future<List<CounterReport>> fetchReport(
        String report, String beginDate, String endDate) {
      begins.add(beginDate);
      return Future.succeededFuture(List.of());
    }

    @Override
    public void close() {
      // nothing to release
    }
  }

  private static class FailingServiceEndpoint implements ServiceEndpoint {

    @Override
    public Future<List<CounterReport>> fetchReport(
        String report, String beginDate, String endDate) {
      return Future.failedFuture("fetch failed");
    }

    @Override
    public void close() {
      // nothing to release
    }
  }

  private static class ThrowingServiceEndpoint implements ServiceEndpoint {

    @Override
    public Future<List<CounterReport>> fetchReport(
        String report, String beginDate, String endDate) {
      throw new IllegalStateException("thrown synchronously");
    }

    @Override
    public void close() {
      // nothing to release
    }
  }

  private static class SingleReportServiceEndpoint implements ServiceEndpoint {

    @Override
    public Future<List<CounterReport>> fetchReport(
        String report, String beginDate, String endDate) {
      return Future.succeededFuture(
          List.of(new CounterReport().withReportName(report).withYearMonth("2026-02")));
    }

    @Override
    public void close() {
      // nothing to release
    }
  }
}
