package org.olf.erm.usage.harvester.periodic;

import static io.vertx.core.ThreadingModel.WORKER;
import static java.util.Objects.requireNonNull;

import io.vertx.core.Context;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.util.concurrent.ExecutionException;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.olf.erm.usage.harvester.WebClientProvider;
import org.olf.erm.usage.harvester.client.ExtCounterReportsClientImpl;
import org.olf.erm.usage.harvester.client.ExtUsageDataProvidersClientImpl;
import org.olf.erm.usage.harvester.errorhandling.ErrorHandlingPgUtil;
import org.olf.erm.usage.harvester.worker.WorkerVerticle;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class HarvestProviderJob extends AbstractHarvestJob {

  private static final Logger LOGGER = LoggerFactory.getLogger(HarvestProviderJob.class);

  private static final int INITIAL_CONCURRENCY = 4;

  @Override
  public void execute(final JobExecutionContext context) throws JobExecutionException {
    final String providerId;
    final String tenantId;
    final Scheduler scheduler;
    final Context vertxContext;
    final Vertx vertx;
    final String okapiUrl;
    try {
      providerId = requireNonNull(getProviderId());
      tenantId = requireNonNull(getTenantId());
      scheduler = requireNonNull(context.getScheduler());
      vertxContext = requireNonNull((Context) scheduler.getContext().get("vertxContext"));
      okapiUrl = requireNonNull(vertxContext.config().getString("okapiUrl"));
      vertx = requireNonNull(vertxContext.owner());
    } catch (SchedulerException | ClassCastException | NullPointerException e) {
      throw new JobExecutionException(e);
    }

    try {
      harvest(scheduler, vertx, okapiUrl, tenantId, providerId);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new JobExecutionException(e);
    } catch (ExecutionException | RuntimeException e) {
      throw new JobExecutionException(e);
    }
  }

  /**
   * Harvests one provider: fetches it, runs a {@link WorkerVerticle} and waits until the run is
   * over. Blocks the calling (Quartz) thread. A retry run starts with the job's retry items instead
   * of the provider's fetch list. Items the run defers are scheduled for a retry once it is over,
   * whether it succeeded or failed.
   */
  private void harvest(
      final Scheduler scheduler,
      final Vertx vertx,
      final String okapiUrl,
      final String tenantId,
      final String providerId)
      throws InterruptedException, ExecutionException {
    final var webClient = WebClientProvider.get(vertx);
    final var counterReportsClient = new ExtCounterReportsClientImpl(okapiUrl, tenantId, webClient);
    final var usageDataProvidersClient =
        new ExtUsageDataProvidersClientImpl(okapiUrl, tenantId, webClient);
    final UsageDataProvider usageDataProvider =
        usageDataProvidersClient
            .getActiveProviderById(providerId)
            .toCompletionStage()
            .toCompletableFuture()
            .get();

    // Create the Verticle and deploy it
    final var workerVerticle =
        new WorkerVerticle(
            counterReportsClient,
            usageDataProvidersClient,
            tenantId,
            usageDataProvider,
            INITIAL_CONCURRENCY,
            ctx -> ErrorHandlingPgUtil.get(ctx, tenantId),
            getInitialItems());
    final Future<String> deployedWorkerVerticle =
        vertx.deployVerticle(workerVerticle, new DeploymentOptions().setThreadingModel(WORKER));

    // Block this Quartz thread until the Verticle is deployed and then until the harvest run is
    // finished. A failed deployment has already been rolled back by Vert.x: nothing to undeploy.
    final String deploymentId =
        deployedWorkerVerticle.toCompletionStage().toCompletableFuture().get();
    try {
      workerVerticle.getFinished().toCompletionStage().toCompletableFuture().get();
    } finally {
      undeploy(vertx, deploymentId);
      // After undeploying, so no item deferred late is missed
      SchedulingUtil.scheduleRetryJob(
          scheduler, tenantId, providerId, workerVerticle.deferredItems());
    }
  }

  /**
   * Undeploys the {@link WorkerVerticle}, which closes its service endpoint, and waits for it.
   * Never throws, so it doesn't hide why the run ended.
   */
  private static void undeploy(final Vertx vertx, final String deploymentId) {
    try {
      vertx.undeploy(deploymentId).toCompletionStage().toCompletableFuture().get();
      LOGGER.info("Undeployed WorkerVerticle {}", deploymentId);
    } catch (InterruptedException e) {
      // The undeploy is under way, we just don't wait for it
      LOGGER.warn("Interrupted while undeploying WorkerVerticle {}", deploymentId);
      Thread.currentThread().interrupt();
    } catch (ExecutionException e) {
      LOGGER.error("Error during undeploying WorkerVerticle {}", deploymentId, e.getCause());
    }
  }
}
