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
import java.util.concurrent.atomic.AtomicReference;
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

  private final ExtCounterReportsClient counterReportsClient;

  private final ExtUsageDataProvidersClient usageDataProvidersClient;

  private final UsageDataProvider usageDataProvider;

  private final int initialConcurrency;

  private final ErrorHandlingLoader errorHandlingLoader;

  private final LoggerContext logCtx;

  private final FetchItemBatch initialItemsPassedIn;

  // Set in start() on the Vert.x context, read by getFinished() and deferredItems() on the Quartz
  // thread.
  private final AtomicReference<DefaultWorkerController> controller = new AtomicReference<>();

  private ServiceEndpoint serviceEndpoint;

  /**
   * @param counterReportsClient the client to retrieve counter reports
   * @param usageDataProvidersClient the client to update the usage data providers state
   * @param tenantId the tenants ID
   * @param usageDataProvider the usage data provider itself, needed by the counter reports client
   *     to create a fetch list
   * @param initialConcurrency the initial maximum number of tasks that are allowed to run in
   *     parallel
   * @param errorHandlingLoader loads the tenant's error handling settings
   */
  public WorkerVerticle(
      final ExtCounterReportsClient counterReportsClient,
      final ExtUsageDataProvidersClient usageDataProvidersClient,
      final String tenantId,
      final UsageDataProvider usageDataProvider,
      final int initialConcurrency,
      final ErrorHandlingLoader errorHandlingLoader) {
    this(
        counterReportsClient,
        usageDataProvidersClient,
        tenantId,
        usageDataProvider,
        initialConcurrency,
        errorHandlingLoader,
        FetchItemBatch.EMPTY);
  }

  /**
   * @param counterReportsClient the client to retrieve counter reports
   * @param usageDataProvidersClient the client to update the usage data providers state
   * @param tenantId the tenants ID
   * @param usageDataProvider the usage data provider itself, needed by the counter reports client
   *     to create a fetch list
   * @param initialConcurrency the initial maximum number of tasks that are allowed to run in
   *     parallel
   * @param errorHandlingLoader loads the tenant's error handling settings
   * @param initialItemsPassedIn the items to fetch; if empty, the run starts with the provider's
   *     fetch list
   */
  public WorkerVerticle(
      final ExtCounterReportsClient counterReportsClient,
      final ExtUsageDataProvidersClient usageDataProvidersClient,
      final String tenantId,
      final UsageDataProvider usageDataProvider,
      final int initialConcurrency,
      final ErrorHandlingLoader errorHandlingLoader,
      final FetchItemBatch initialItemsPassedIn) {
    this.counterReportsClient = counterReportsClient;
    this.usageDataProvidersClient = usageDataProvidersClient;
    this.usageDataProvider = usageDataProvider;
    this.initialConcurrency = initialConcurrency;
    this.errorHandlingLoader = errorHandlingLoader;
    this.initialItemsPassedIn = requireNonNull(initialItemsPassedIn);

    this.logCtx = new LoggerContext(tenantId, usageDataProvider.getLabel());
  }

  @Override
  public void start() {
    LOGGER.info(logCtx.createMsg("Deploying WorkerVerticle"));
    serviceEndpoint = ServiceEndpointFactory.createServiceEndpoint(vertx, usageDataProvider);

    try {
      // Only update the last harvesting date for regular harvesting runs, not for retry runs
      if (initialItemsPassedIn.isEmpty()) {
        updateUDPLastHarvestingDate();
      }

      final var ctrl = new DefaultWorkerController(vertx, initialConcurrency);
      controller.set(ctrl);

      final var uploader = new Uploader(counterReportsClient, ctrl, logCtx);
      final var errorHandler =
          DownloadErrorHandler.create(
              logCtx, ctrl, serviceEndpoint.getErrorHandlingStrategy(usageDataProvider));
      final var downloader =
          new Downloader(
              counterReportsClient, usageDataProvider, serviceEndpoint, logCtx, errorHandler);
      final var orchestrator = new Orchestrator(downloader, uploader, ctrl, logCtx);

      // Either use the passed in 'FetchItemBatch', otherwise retrieve it from the 'Downloader'
      final Future<List<QueueItem>> initialItems =
          initialItemsPassedIn.isPresent()
              ? Future.succeededFuture(QueueItem.createList(initialItemsPassedIn))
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
            t -> LOGGER.error(logCtx.createMsg("Error during processing, {}", t.getMessage()), t));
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
    return errorHandlingLoader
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
    usageDataProvidersClient
        .updateUDPLastHarvestingDate(usageDataProvider, Date.from(Instant.now()))
        .onSuccess(v -> LOGGER.info(logCtx.createMsg("Updated harvestingDate")))
        .onFailure(t -> LOGGER.error(logCtx.createMsg(t.getMessage()), t));
  }

  /** Loads the tenant's error handling settings. */
  @FunctionalInterface
  public interface ErrorHandlingLoader {
    Future<ErrorHandling> load(Context context);
  }
}
