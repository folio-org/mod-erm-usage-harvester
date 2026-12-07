package org.olf.erm.usage.harvester.periodic;

import static io.vertx.core.ThreadingModel.WORKER;
import static java.util.Objects.requireNonNull;
import static org.olf.erm.usage.harvester.worker.WorkerVerticle.WorkerStoppedException;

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
import org.quartz.DisallowConcurrentExecution;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Harvests one provider. A regular run starts with the provider's fetch list, a retry run with the
 * items its trigger carries. The job never runs twice at the same time: a regular run requested
 * during a retry run is a second trigger of the same job, which Quartz blocks until the retry run
 * is over. The retry run notices the waiting trigger and stops before its next download. Any run
 * stops the same way once its job is deleted because the tenant was disabled.
 */
@DisallowConcurrentExecution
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
   *
   * <p>A retry run stops before its next download once a regular run of the provider is waiting:
   * the regular run covers its items, and Quartz starts it as soon as the retry run is over. A
   * stopped retry run ends normally, and its deferred items aren't retried.
   *
   * <p>Any run stops before its next download once its job is deleted, because the tenant was
   * disabled (see {@link SchedulingUtil#deleteAllJobs(String)}). It schedules no retry.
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
    final var jobState = new JobStateMachine(scheduler, tenantId, providerId, isRetryRun());
    final var workerVerticle =
        new WorkerVerticle(
            counterReportsClient,
            usageDataProvidersClient,
            tenantId,
            usageDataProvider,
            INITIAL_CONCURRENCY,
            ctx -> ErrorHandlingPgUtil.get(ctx, tenantId),
            getInitialItems(),
            jobState::isStopRequested);
    final Future<String> deployedWorkerVerticle =
        vertx.deployVerticle(workerVerticle, new DeploymentOptions().setThreadingModel(WORKER));

    // Block this Quartz thread until the Verticle is deployed and then until the harvest run is
    // finished. A failed deployment has already been rolled back by Vert.x: nothing to undeploy.
    final String deploymentId =
        deployedWorkerVerticle.toCompletionStage().toCompletableFuture().get();
    var hasWorkerBeenStopped = false;
    try {
      workerVerticle.getFinished().toCompletionStage().toCompletableFuture().get();
    } catch (ExecutionException e) {
      if (!(e.getCause() instanceof WorkerStoppedException)) {
        throw e;
      }
      hasWorkerBeenStopped = true;
      if (jobState.isJobDeleted()) {
        LOGGER.info("Tenant: {}, Provider: {}, tenant disabled, run stopped", tenantId, providerId);
      } else {
        LOGGER.info(
            "Tenant: {}, Provider: {}, retry run canceled, a regular run starts after it",
            tenantId,
            providerId);
      }
    } finally {
      undeploy(vertx, deploymentId);
      // A stopped run schedules no retry, nor does a run whose tenant was disabled after its last
      // download
      if (!hasWorkerBeenStopped && !jobState.isJobDeleted()) {
        SchedulingUtil.scheduleRetryJob(
            scheduler, tenantId, providerId, workerVerticle.deferredItems());
      }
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

  /** Helper to keep track of a job's state */
  private record JobStateMachine(
      Scheduler scheduler, String tenantId, String providerId, boolean isRetryRun) {

    boolean isStopRequested() {
      return isJobDeleted() || (isRetryRun && isRegularRunWaiting());
    }

    boolean isJobDeleted() {
      try {
        return !scheduler.checkExists(new JobKey(providerId, tenantId));
      } catch (SchedulerException e) {
        LOGGER.warn(
            "Tenant: {}, Provider: {}, can't check whether the job still exists: {}",
            tenantId,
            providerId,
            e.getMessage());
        return false;
      }
    }

    private boolean isRegularRunWaiting() {
      try {
        return scheduler.checkExists(SchedulingUtil.regularTriggerKey(tenantId, providerId));
      } catch (SchedulerException e) {
        LOGGER.warn(
            "Tenant: {}, Provider: {}, can't check for a waiting regular run: {}",
            tenantId,
            providerId,
            e.getMessage());
        return false;
      }
    }
  }
}
