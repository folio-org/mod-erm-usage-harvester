package org.olf.erm.usage.harvester.worker;

import static java.util.Objects.requireNonNull;
import static org.olf.erm.usage.harvester.ExceptionUtil.getMessageOrToString;
import static org.olf.erm.usage.harvester.worker.WorkerController.DefaultWorkerController;
import static org.olf.erm.usage.harvester.worker.WorkerController.QueueItem;

import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.Future;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.folio.rest.jaxrs.model.ErrorHandling;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.olf.erm.usage.harvester.client.ExtCounterReportsClient;
import org.olf.erm.usage.harvester.client.ExtUsageDataProvidersClient;
import org.olf.erm.usage.harvester.client.ServiceEndpointFactory;
import org.olf.erm.usage.harvester.endpoints.ServiceEndpoint;
import org.olf.erm.usage.harvester.errorhandling.ErrorHandlingDefaults;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * WorkerVerticle is a Vert.x Verticle responsible for downloading and uploading counter reports
 * from a specified usage data provider. It manages the lifecycle of the downloading and uploading
 * process, including handling failures, managing concurrency, and updating the usage data
 * provider's state. A run starts with the provider's fetch list, or with the given initial items
 * instead.
 *
 * <p>The verticle doesn't undeploy itself: whoever deployed it undeploys it once {@link
 * #getFinished()} has completed or failed, which closes the service endpoint in {@link #stop()}.
 */
public class WorkerVerticle extends AbstractVerticle {

  private static final Logger LOGGER = LoggerFactory.getLogger(WorkerVerticle.class);

  private final TenantServices tenant;

  private final UsageDataProvider usageDataProvider;

  private final RunOptions run;

  private final LoggerContext logCtx;

  // Set in start() on the Vert.x context, read by getFinished() and deferredItems() on the Quartz
  // thread.
  private final AtomicReference<DefaultWorkerController> controller = new AtomicReference<>();

  private ServiceEndpoint serviceEndpoint;

  /**
   * @param tenant the tenant's services the run reads from and writes to
   * @param usageDataProvider the usage data provider itself, needed by the counter reports client
   *     to create a fetch list
   * @param run how the run goes: what it starts with, how parallel it starts, and when it stops
   */
  public WorkerVerticle(
      final TenantServices tenant,
      final UsageDataProvider usageDataProvider,
      final RunOptions run) {
    this.tenant = requireNonNull(tenant);
    this.usageDataProvider = requireNonNull(usageDataProvider);
    this.run = requireNonNull(run);

    this.logCtx = new LoggerContext(tenant.tenantId(), usageDataProvider.getLabel());
  }

  @Override
  public void start() {
    LOGGER.info(logCtx.createMsg("Deploying WorkerVerticle"));
    serviceEndpoint = ServiceEndpointFactory.createServiceEndpoint(vertx, usageDataProvider);

    try {
      // Only update the last harvesting date for regular harvesting runs, not for retry runs
      if (run.initialItems().isEmpty()) {
        updateUDPLastHarvestingDate();
      }

      final var ctrl =
          new DefaultWorkerController(vertx, run.initialConcurrency(), run.stopReason());
      controller.set(ctrl);

      final var uploader = new Uploader(tenant.counterReports(), ctrl::abort, logCtx);
      final var errorHandler =
          DownloadErrorHandler.create(
              logCtx, ctrl, serviceEndpoint.getErrorHandlingStrategy(usageDataProvider));
      final var downloader =
          new Downloader(
              tenant.counterReports(), usageDataProvider, serviceEndpoint, logCtx, errorHandler);
      final var orchestrator = new Orchestrator(downloader, uploader, ctrl, logCtx);

      // Either use the passed in 'FetchItemBatch', otherwise retrieve it from the 'Downloader'
      final Future<List<QueueItem>> initialItems =
          run.initialItems().isPresent()
              ? Future.succeededFuture(QueueItem.createList(run.initialItems()))
              : getMaxFailedAttempts().flatMap(downloader::getFetchList).map(QueueItem::createList);

      // Starting the 'Orchestrator' means downloading the reports and uploading them
      orchestrator.startWith(initialItems);
    } catch (RuntimeException e) {
      // Vert.x does not call stop() when start() fails
      closeServiceEndpoint();
      throw e;
    }
  }

  @Override
  public void stop() {
    closeServiceEndpoint();
  }

  private void closeServiceEndpoint() {
    if (serviceEndpoint != null) {
      serviceEndpoint.close();
    }
  }

  /**
   * @return a future that completes when the processing of all queue items is finished, or fails
   *     when the run was aborted; either way, the verticle is still deployed then
   */
  public Future<Void> getFinished() {
    final var ctrl = controller.get();
    if (ctrl == null) {
      return Future.failedFuture("WorkerVerticle never started");
    }

    return ctrl.getFinished()
        .future()
        .onSuccess(v -> LOGGER.info(logCtx.createMsg("Processing completed")))
        .onFailure(
            t -> {
              if (t instanceof WorkerStoppedException) {
                LOGGER.info(logCtx.createMsg("Processing stopped: {}", t.getMessage()));
              } else {
                LOGGER.error(logCtx.createMsg("Error during processing, {}", t.getMessage()), t);
              }
            });
  }

  /**
   * @return a batch of the deferred items, or {@link FetchItemBatch#EMPTY} if the WorkerVerticle
   *     was never started (e.g. the deployment failed)
   */
  public FetchItemBatch deferredItems() {
    final var ctrl = controller.get();
    return ctrl == null ? FetchItemBatch.EMPTY : FetchItemBatch.of(ctrl.deferred());
  }

  private Future<Integer> getMaxFailedAttempts() {
    return tenant
        .errorHandling()
        .load(context)
        .map(
            errorHandling ->
                Objects.requireNonNullElse(
                    errorHandling.getMaxFailedAttempts(),
                    ErrorHandlingDefaults.MAX_FAILED_ATTEMPTS))
        .onFailure(
            t ->
                LOGGER.error(
                    logCtx.createMsg(
                        "Failed getting maxFailedAttempts: {}", getMessageOrToString(t))))
        .onSuccess(s -> LOGGER.info(logCtx.createMsg("Using maxFailedAttempts={}", s)));
  }

  private void updateUDPLastHarvestingDate() {
    tenant
        .usageDataProviders()
        .updateUDPLastHarvestingDate(usageDataProvider, Date.from(Instant.now()))
        .onSuccess(v -> LOGGER.info(logCtx.createMsg("Updated harvestingDate")))
        .onFailure(t -> LOGGER.error(logCtx.createMsg(t.getMessage()), t));
  }

  /**
   * The tenant's services a run reads from and writes to; all bound to one tenant.
   *
   * @param tenantId the tenant's ID
   * @param counterReports the client to retrieve and upload counter reports
   * @param usageDataProviders the client to update the usage data provider's state
   * @param errorHandling loads the tenant's error handling settings
   */
  public record TenantServices(
      String tenantId,
      ExtCounterReportsClient counterReports,
      ExtUsageDataProvidersClient usageDataProviders,
      ErrorHandlingLoader errorHandling) {

    public TenantServices {
      requireNonNull(tenantId);
      requireNonNull(counterReports);
      requireNonNull(usageDataProviders);
      requireNonNull(errorHandling);
    }
  }

  /**
   * How a run goes: what it starts with, how parallel it starts, and when it stops.
   *
   * @param initialItems the items to fetch; if empty, the run starts with the provider's fetch list
   * @param initialConcurrency the initial maximum number of tasks that are allowed to run in
   *     parallel; at least 1
   * @param stopReason asked on the verticle's worker thread before each download, so it may block;
   *     once it answers with a reason, the run is aborted and {@link #getFinished()} fails with a
   *     {@link WorkerStoppedException} whose message contains the reason
   */
  public record RunOptions(
      FetchItemBatch initialItems, int initialConcurrency, Supplier<Optional<String>> stopReason) {

    public RunOptions {
      requireNonNull(initialItems);
      requireNonNull(stopReason);
      if (initialConcurrency < 1) {
        throw new IllegalArgumentException(
            "initialConcurrency must be at least 1, but was " + initialConcurrency);
      }
    }
  }

  /**
   * Loads the tenant's error handling settings. The verticle calls it on its own context, at most
   * once per run, and only when the run starts with the provider's fetch list. Further error
   * handling options are read through it as well.
   */
  @FunctionalInterface
  public interface ErrorHandlingLoader {
    Future<ErrorHandling> load(Context context);
  }

  /** The cause of a run that was aborted because a stop was requested; the message says why */
  public static final class WorkerStoppedException extends RuntimeException {
    WorkerStoppedException(final String message) {
      super(message);
    }
  }
}
