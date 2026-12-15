package org.olf.erm.usage.harvester.periodic;

import static io.vertx.core.ThreadingModel.WORKER;
import static java.util.Objects.requireNonNull;
import static org.olf.erm.usage.harvester.worker.WorkerVerticle.ErrorHandlingStrategyProvider;
import static org.olf.erm.usage.harvester.worker.WorkerVerticle.RunOptions;
import static org.olf.erm.usage.harvester.worker.WorkerVerticle.TenantServices;
import static org.olf.erm.usage.harvester.worker.WorkerVerticle.WorkerStoppedException;

import io.vertx.core.Context;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import org.folio.rest.jaxrs.model.ErrorHandling;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.olf.erm.usage.harvester.WebClientProvider;
import org.olf.erm.usage.harvester.client.ExtCounterReportsClientImpl;
import org.olf.erm.usage.harvester.client.ExtUsageDataProvidersClientImpl;
import org.olf.erm.usage.harvester.errorhandling.ErrorHandlingPgUtil;
import org.olf.erm.usage.harvester.errorhandling.ErrorHandlingResolver;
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
 * is over. The retry run notices the waiting trigger and stops before its next download. A regular
 * run deletes the provider's waiting retry job when it starts, since its fetch list covers the
 * retry job's items. Any run stops before its next download once its job is deleted because the
 * tenant was disabled.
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
      harvest(scheduler, vertxContext, vertx, okapiUrl, tenantId, providerId);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new JobExecutionException(e);
    } catch (ExecutionException | RuntimeException e) {
      throw new JobExecutionException(e);
    }
  }

  /**
   * Harvests one provider: fetches it, resolves the error handling settings that apply to it, runs
   * a {@link WorkerVerticle} and waits until the run is over. Blocks the calling (Quartz) thread. A
   * retry run starts with the job's retry items instead of the provider's fetch list, a regular run
   * first deletes the provider's waiting retry job. Items the run has deferred are scheduled for a
   * retry once it is over, even if it failed; items deferred after a failure has aborted the run
   * are dropped. Nothing is scheduled if the run was stopped.
   */
  private void harvest(
      final Scheduler scheduler,
      final Context vertxContext,
      final Vertx vertx,
      final String okapiUrl,
      final String tenantId,
      final String providerId)
      throws InterruptedException, ExecutionException {
    // A regular run covers the items of a waiting retry job, so delete it
    if (isRegularRun()) {
      SchedulingUtil.deleteRetryJob(scheduler, tenantId, providerId);
    }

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
    // The settings that apply to this provider, with every option set
    final ErrorHandling errorHandling =
        ErrorHandlingResolver.resolve(
            usageDataProvider,
            ErrorHandlingPgUtil.get(vertxContext, tenantId)
                .toCompletionStage()
                .toCompletableFuture()
                .get());

    // Create the Verticle and deploy it
    final var jobState = new JobStateMachine(scheduler, tenantId, providerId, isRetryRun());
    final var workerVerticle =
        new WorkerVerticle(
            new TenantServices(tenantId, counterReportsClient, usageDataProvidersClient),
            usageDataProvider,
            ErrorHandlingStrategyProvider.endpointOrDefault(
                usageDataProvider, errorHandling.getCounterExceptionOptions()),
            new RunOptions(
                getInitialItems(),
                errorHandling.getMaxFailedAttempts(),
                INITIAL_CONCURRENCY,
                jobState::stopReason));
    final Future<String> deployedWorkerVerticle =
        vertx.deployVerticle(workerVerticle, new DeploymentOptions().setThreadingModel(WORKER));

    // Block this Quartz thread until the Verticle is deployed and then until the harvest run is
    // finished. A failed deployment has already been rolled back by Vert.x: nothing to undeploy.
    final String deploymentId =
        deployedWorkerVerticle.toCompletionStage().toCompletableFuture().get();
    try {
      workerVerticle.getFinished().toCompletionStage().toCompletableFuture().get();
    } catch (ExecutionException e) {
      if (!(e.getCause() instanceof WorkerStoppedException)) {
        throw e;
      }

      // Keep a note that the worker was stopped, so we don't schedule a retry: the tenant was
      // disabled, or a waiting regular run covers the deferred items
      jobState.markWorkerStopped();
    } finally {
      // Undeploy in any case, which closes the service endpoint
      undeploy(vertx, deploymentId);

      // Only schedule a retry for deferred items if the run wasn't stopped and no stop condition
      // holds now. A retry job scheduled anyway while a regular run waits is deleted by that run.
      final var deferredItems = workerVerticle.deferredItems();
      if (!deferredItems.isEmpty() && jobState.canScheduleRetry()) {
        SchedulingUtil.scheduleRetryJob(scheduler, tenantId, providerId, deferredItems);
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
  private static final class JobStateMachine {

    private final Scheduler scheduler;
    private final String tenantId;
    private final String providerId;
    private final boolean isRetryRun;
    private boolean hasWorkerStopped;

    JobStateMachine(
        final Scheduler scheduler,
        final String tenantId,
        final String providerId,
        final boolean isRetryRun) {
      this.scheduler = scheduler;
      this.tenantId = tenantId;
      this.providerId = providerId;
      this.isRetryRun = isRetryRun;
      this.hasWorkerStopped = false;
    }

    void markWorkerStopped() {
      this.hasWorkerStopped = true;
    }

    /**
     * @return {@code false} if the tenant was disabled, or the run was stopped or a regular run is
     *     waiting. The latter two only save storing a retry job the regular run deletes right away.
     */
    boolean canScheduleRetry() {
      return !hasWorkerStopped && stopReason().isEmpty();
    }

    /**
     * @return why the run has to stop before its next download, or empty if it may go on
     */
    Optional<String> stopReason() {
      if (isJobDeleted()) {
        return Optional.of("its job was deleted, because the tenant was disabled");
      }
      if (isRetryRun && isRegularRunWaiting()) {
        return Optional.of(
            "a regular run is waiting, it covers the retry run's items and starts after it");
      }
      return Optional.empty();
    }

    private boolean isJobDeleted() {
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
