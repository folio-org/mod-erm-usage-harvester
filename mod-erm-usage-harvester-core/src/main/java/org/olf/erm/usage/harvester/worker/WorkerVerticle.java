package org.olf.erm.usage.harvester.worker;

import static java.util.Objects.requireNonNull;
import static org.olf.erm.usage.harvester.worker.WorkerController.DefaultWorkerController;
import static org.olf.erm.usage.harvester.worker.WorkerController.QueueItem;

import io.vertx.core.AbstractVerticle;
import io.vertx.core.Future;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.folio.rest.jaxrs.model.CounterExceptionOptions;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.olf.erm.usage.harvester.client.ExtCounterReportsClient;
import org.olf.erm.usage.harvester.client.ExtUsageDataProvidersClient;
import org.olf.erm.usage.harvester.client.ServiceEndpointFactory;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingStrategy;
import org.olf.erm.usage.harvester.endpoints.ServiceEndpoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * WorkerVerticle is a Vert.x Verticle responsible for downloading and uploading counter reports
 * from a specified usage data provider. It manages the lifecycle of the downloading and uploading
 * process, including handling failures, managing concurrency, and updating the usage data
 * provider's state. A run starts with the provider's fetch list, or with the given initial items
 * instead.
 *
 * <p>The Verticle doesn't undeploy itself: whoever deployed it undeploys it once {@link
 * #getFinished()} has completed or failed, which closes the service endpoint in {@link #stop()}.
 */
public class WorkerVerticle extends AbstractVerticle {

  private static final Logger LOGGER = LoggerFactory.getLogger(WorkerVerticle.class);

  private final TenantServices tenant;

  private final UsageDataProvider usageDataProvider;

  private final ErrorHandlingStrategyProvider strategyProvider;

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
   * @param strategyProvider provides the strategy for failed downloads, once the service endpoint
   *     is created
   * @param run how the run goes: what it starts with, how parallel it starts, and when it stops
   */
  public WorkerVerticle(
      final TenantServices tenant,
      final UsageDataProvider usageDataProvider,
      final ErrorHandlingStrategyProvider strategyProvider,
      final RunOptions run) {
    this.tenant = requireNonNull(tenant);
    this.usageDataProvider = requireNonNull(usageDataProvider);
    this.strategyProvider = requireNonNull(strategyProvider, "strategyProvider must not be null");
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

      final var strategy = requireNonNull(strategyProvider.get(serviceEndpoint));
      final var uploader = new Uploader(tenant.counterReports(), ctrl::abort, logCtx);
      final var errorHandler = DownloadErrorHandler.create(logCtx, ctrl, strategy);
      final var downloader =
          new Downloader(
              tenant.counterReports(), usageDataProvider, serviceEndpoint, logCtx, errorHandler);
      final var orchestrator = new Orchestrator(downloader, uploader, ctrl, logCtx);

      // Either use the passed in 'FetchItemBatch', otherwise retrieve it from the 'Downloader'
      final Future<List<QueueItem>> initialItems;
      if (run.initialItems().isPresent()) {
        initialItems = Future.succeededFuture(QueueItem.createList(run.initialItems()));
      } else {
        final int maxFailedAttempts = run.maxFailedAttempts();
        LOGGER.info(logCtx.createMsg("Using maxFailedAttempts={}", maxFailedAttempts));
        initialItems = downloader.getFetchList(maxFailedAttempts).map(QueueItem::createList);
      }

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
   *     when the run was aborted; either way, the Verticle is still deployed then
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
   */
  public record TenantServices(
      String tenantId,
      ExtCounterReportsClient counterReports,
      ExtUsageDataProvidersClient usageDataProviders) {

    public TenantServices {
      requireNonNull(tenantId);
      requireNonNull(counterReports);
      requireNonNull(usageDataProviders);
    }
  }

  /**
   * How a run goes: what it starts with, how parallel it starts, and when it stops.
   *
   * @param initialItems the items to fetch; if empty, the run starts with the provider's fetch list
   * @param maxFailedAttempts months whose failed report has reached this number of attempts are
   *     left out of the provider's fetch list; only used when {@code initialItems} is empty; at
   *     least 1
   * @param initialConcurrency the initial maximum number of tasks that are allowed to run in
   *     parallel; at least 1
   * @param stopReason asked on the Verticle's worker thread before each download, so it may block;
   *     once it answers with a reason, the run is aborted and {@link #getFinished()} fails with a
   *     {@link WorkerStoppedException} whose message contains the reason
   */
  public record RunOptions(
      FetchItemBatch initialItems,
      int maxFailedAttempts,
      int initialConcurrency,
      Supplier<Optional<String>> stopReason) {

    public RunOptions {
      requireNonNull(initialItems);
      requireNonNull(stopReason);
      if (maxFailedAttempts < 1) {
        throw new IllegalArgumentException(
            "maxFailedAttempts must be at least 1, but was " + maxFailedAttempts);
      }
      if (initialConcurrency < 1) {
        throw new IllegalArgumentException(
            "initialConcurrency must be at least 1, but was " + initialConcurrency);
      }
    }
  }

  /**
   * Provides the strategy for failed downloads of a run. The Verticle calls it once per run, in
   * {@link #start()}, with the service endpoint it has just created for the provider.
   */
  @FunctionalInterface
  public interface ErrorHandlingStrategyProvider {
    ErrorHandlingStrategy get(ServiceEndpoint serviceEndpoint);

    /**
     * Provides the endpoint's own strategy if it ships one, otherwise the harvester's {@link
     * DefaultErrorHandlingStrategy}.
     *
     * @param usageDataProvider the provider failed reports are created for
     * @param options the effective options per COUNTER exception code for this provider, with every
     *     option set
     */
    static ErrorHandlingStrategyProvider endpointOrDefault(
        final UsageDataProvider usageDataProvider, final CounterExceptionOptions options) {
      return endpoint ->
          endpoint
              .getErrorHandlingStrategy(usageDataProvider)
              .orElseGet(() -> new DefaultErrorHandlingStrategy(usageDataProvider, options));
    }
  }

  /** The cause of a run that was aborted because a stop was requested; the message says why */
  public static final class WorkerStoppedException extends RuntimeException {
    WorkerStoppedException(final String message) {
      super(message);
    }
  }
}
