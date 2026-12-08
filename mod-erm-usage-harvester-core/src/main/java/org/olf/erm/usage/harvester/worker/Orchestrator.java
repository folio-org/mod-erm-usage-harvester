package org.olf.erm.usage.harvester.worker;

import static org.olf.erm.usage.harvester.ExceptionUtil.getMessageOrToString;
import static org.olf.erm.usage.harvester.worker.WorkerController.QueueItem;
import static org.olf.erm.usage.harvester.worker.WorkerVerticle.WorkerStoppedException;

import io.vertx.core.Future;
import java.util.List;
import org.folio.rest.jaxrs.model.CounterReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Drives a harvest run: determines which reports to harvest (the given initial items or the
 * provider's fetch list), fetches them from the provider and uploads them to storage. Queueing and
 * ending the run are left to the {@link WorkerController}.
 */
final class Orchestrator {

  private static final Logger LOGGER = LoggerFactory.getLogger(Orchestrator.class);

  private final LoggerContext logCtx;

  private final Downloader downloader;

  private final Uploader uploader;

  private final WorkerController controller;

  /**
   * @param downloader the helper responsible for downloading the item from the UDP
   * @param uploader the helper responsible for uploading the report to the storage
   * @param controller the worker controller
   * @param logCtx the logger context
   */
  Orchestrator(
      final Downloader downloader,
      final Uploader uploader,
      final WorkerController controller,
      final LoggerContext logCtx) {
    this.logCtx = logCtx;
    this.downloader = downloader;
    this.uploader = uploader;
    this.controller = controller;
  }

  /**
   * Starts the run: downloads the reports for the initial items and uploads them. An empty list
   * ends the run, a failure loading the items aborts the run.
   *
   * @param initialItems the items to start with
   */
  void startWith(final Future<List<QueueItem>> initialItems) {
    initialItems.onSuccess(this::onInitialItemsSuccess).onFailure(this::onInitialItemsFailure);
  }

  private void onInitialItemsSuccess(final List<QueueItem> queueItems) {
    LOGGER.info(logCtx.createMsg("Succeeded loading {} items", queueItems.size()));
    if (queueItems.isEmpty()) {
      controller.end();
      return;
    }

    controller.enqueue(queueItems);
    controller.startQueueWith(this::dispatch);
  }

  /**
   * Downloads and uploads the reports of one queue item, unless a stop was requested: then the run
   * is aborted instead. Any failure, including an exception thrown synchronously while downloading,
   * results in a failed future and is logged, since the {@link WorkerController} does not look at
   * the outcome.
   */
  private Future<Void> dispatch(final QueueItem queueItem) {
    return Future.succeededFuture()
        .map(v -> controller.stopReason())
        .compose(
            stopReason ->
                stopReason
                    .map(reason -> abortRun(queueItem, reason))
                    .orElseGet(() -> process(queueItem)))
        .onFailure(t -> onDispatchFailure(t, queueItem));
  }

  private Future<Void> abortRun(final QueueItem queueItem, final String reason) {
    final var message = "Stopped before downloading " + queueItem.item() + ": " + reason;
    LOGGER.info(logCtx.createMsg("{}, aborting the run", message));
    controller.abort(new WorkerStoppedException(message));
    return Future.succeededFuture();
  }

  private Future<Void> process(final QueueItem queueItem) {
    return downloader
        .downloadReports(queueItem)
        .compose(reports -> uploadUnlessAborted(reports, queueItem));
  }

  private void onDispatchFailure(final Throwable throwable, final QueueItem queueItem) {
    LOGGER.error(
        logCtx.createMsg("Failed to process {}: {}", queueItem, getMessageOrToString(throwable)),
        throwable);
  }

  private Future<Void> uploadUnlessAborted(
      final List<CounterReport> reports, final QueueItem queueItem) {
    if (controller.isAborted()) {
      LOGGER.info(
          logCtx.createMsg(
              "Discarding {} report(s) of {}, the run was aborted",
              reports.size(),
              queueItem.item()));
      return Future.succeededFuture();
    }
    return uploader.uploadReports(reports);
  }

  private void onInitialItemsFailure(final Throwable throwable) {
    LOGGER.error(logCtx.createMsg("Failed to load items"), throwable);
    controller.abort(throwable);
  }
}
