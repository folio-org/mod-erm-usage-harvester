package org.olf.erm.usage.harvester.worker;

import static org.olf.erm.usage.harvester.ExceptionUtil.getMessageOrToString;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.GiveUp;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.GiveUpSlowDown;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.RetryLater;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.RetryNow;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.Throttle;
import static org.olf.erm.usage.harvester.worker.WorkerController.QueueItem;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import org.folio.rest.jaxrs.model.CounterReport;
import org.olf.erm.usage.harvester.ClockProvider;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.endpoints.Attempts;
import org.olf.erm.usage.harvester.endpoints.CounterApiException;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingStrategy;
import org.olf.erm.usage.harvester.endpoints.ServiceEndpoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An interface that handles one of the exceptions we expect to be thrown from {@link
 * ServiceEndpoint#fetchReport(String, String, String)}.
 */
@FunctionalInterface
interface FetcherErrorHandler {

  /**
   * Handles the exception thrown from {@link ServiceEndpoint#fetchReport(String, String, String)}
   *
   * @param t the thrown exception
   * @param queueItem the queue item the exception was thrown for
   * @return a list of counter reports containing some information about the exception we received
   */
  List<CounterReport> handleException(Throwable t, QueueItem queueItem);

  static FetcherErrorHandler create(
      final LoggerContext logCtx,
      final WorkerController controller,
      final ErrorHandlingStrategy strategy) {
    return create(logCtx, controller, strategy, ClockProvider.getClock());
  }

  /**
   * Like {@link #create(LoggerContext, WorkerController, ErrorHandlingStrategy)}, with the clock
   * used to compute the due time of parked items. Only used for tests.
   */
  static FetcherErrorHandler create(
      final LoggerContext logCtx,
      final WorkerController controller,
      final ErrorHandlingStrategy strategy,
      final Clock clock) {
    return new DefaultErrorHandler(logCtx, controller, strategy, clock);
  }

  class DefaultErrorHandler implements FetcherErrorHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultErrorHandler.class);

    private final LoggerContext logCtx;

    private final WorkerController controller;

    private final ErrorHandlingStrategy strategy;

    private final Clock clock;

    /** {@inheritDoc} */
    @Override
    public List<CounterReport> handleException(Throwable t, QueueItem queueItem) {
      LOGGER.info(logCtx.createMsg("{} Received {}", queueItem.item(), getMessageOrToString(t)));

      final var errorHandlingResult =
          strategy.handleFetchError(queueItem.item(), queueItem.attempts(), t);

      if (t instanceof CounterApiException e) {
        LOGGER.info(
            logCtx.createMsg(
                "{} COUNTER exception code(s) {}, delivered in {}, handled as {}",
                queueItem.item(),
                e.codes(),
                e.delivery(),
                errorHandlingResult.getClass().getSimpleName()));
      }

      return switch (errorHandlingResult) {
        case Throttle(var items, var throttleCount) ->
            handleThrottle(items, queueItem.attempts().withThrottleCount(throttleCount), queueItem);
        case RetryNow(var items) ->
            handleRetryNow(items, queueItem.attempts().withThrottleCount(0), queueItem);
        case GiveUpSlowDown(var reports) -> handleGiveUpSlowDown(reports, queueItem);
        case GiveUp(var reports) -> handleGiveUp(reports, queueItem);
        case RetryLater(var items, var retryCount, var delay, var reason) ->
            handleRetryLater(items, retryCount, delay, reason, queueItem);
      };
    }

    private List<CounterReport> handleThrottle(
        final List<FetchItem> items, final Attempts attempts, final QueueItem queueItem) {
      LOGGER.info(logCtx.createMsg("Concurrency disabled for {}", queueItem));
      controller.disableConcurrency();

      return handleRetryNow(items, attempts, queueItem);
    }

    private List<CounterReport> handleRetryNow(
        final List<FetchItem> items, final Attempts attempts, final QueueItem queueItem) {
      final var queueItems = QueueItem.createQueueItemList(items, attempts);
      LOGGER.info(logCtx.createMsg("Re-queueing {} item(s) for {}", queueItems.size(), queueItem));
      controller.enqueue(queueItems);

      return Collections.emptyList();
    }

    private List<CounterReport> handleGiveUpSlowDown(
        final List<CounterReport> reports, final QueueItem queueItem) {
      LOGGER.info(logCtx.createMsg("Concurrency disabled for {}", queueItem));
      controller.disableConcurrency();

      return handleGiveUp(reports, queueItem);
    }

    private List<CounterReport> handleGiveUp(
        final List<CounterReport> reports, final QueueItem queueItem) {
      LOGGER.info(logCtx.createMsg("Reports with errors to be uploaded for {}", queueItem));
      return reports;
    }

    private List<CounterReport> handleRetryLater(
        final List<FetchItem> items,
        final int retryCount,
        final Duration delay,
        final String reason,
        final QueueItem queueItem) {
      final var dueAt = Instant.now(clock).plus(delay);
      LOGGER.info(
          logCtx.createMsg(
              "Parking {} item(s) for {} until {} with retry count {}: {}",
              items.size(),
              queueItem,
              dueAt,
              retryCount,
              reason));
      controller.park(items, retryCount, dueAt, reason);

      return Collections.emptyList();
    }

    private DefaultErrorHandler(
        final LoggerContext logCtx,
        final WorkerController controller,
        final ErrorHandlingStrategy strategy,
        final Clock clock) {
      this.logCtx = logCtx;
      this.controller = controller;
      this.strategy = strategy;
      this.clock = clock;
    }
  }
}
