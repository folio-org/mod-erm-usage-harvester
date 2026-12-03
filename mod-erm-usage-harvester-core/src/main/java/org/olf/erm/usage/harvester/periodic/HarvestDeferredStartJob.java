package org.olf.erm.usage.harvester.periodic;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.JobBuilder;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.SimpleScheduleBuilder;
import org.quartz.TriggerBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A regular run that was requested while a retry run of the same provider was in progress. The job
 * checks every {@link #CHECK_INTERVAL} whether the retry run is over, and then starts the regular
 * run. The retry run is not canceled.
 */
@DisallowConcurrentExecution
public class HarvestDeferredStartJob extends AbstractHarvestJob {

  /** How often the job checks whether the retry run is over. */
  static final Duration CHECK_INTERVAL = Duration.ofSeconds(5);

  static final String START_KEY_PREFIX = "start::";

  private static final Logger LOGGER = LoggerFactory.getLogger(HarvestDeferredStartJob.class);

  /**
   * @return the key of the provider's deferred start
   */
  static JobKey startJobKey(final String tenantId, final String providerId) {
    return new JobKey(START_KEY_PREFIX + providerId, tenantId);
  }

  /**
   * Creates the provider's deferred start. It checks for the first time one {@link #CHECK_INTERVAL}
   * from now.
   *
   * @throws SchedulerException if the job can't be stored, e.g. because it exists already
   */
  static void schedule(final Scheduler scheduler, final String tenantId, final String providerId)
      throws SchedulerException {
    final var jobKey = startJobKey(tenantId, providerId);
    final var jobDetail =
        JobBuilder.newJob(HarvestDeferredStartJob.class)
            .withIdentity(jobKey)
            .usingJobData(DATAKEY_TENANT, tenantId)
            .usingJobData(DATAKEY_PROVIDER_ID, providerId)
            .build();
    final var trigger =
        TriggerBuilder.newTrigger()
            .withIdentity(jobKey.getName(), jobKey.getGroup())
            .forJob(jobKey)
            .startAt(Date.from(Instant.now().plus(CHECK_INTERVAL)))
            .withSchedule(
                SimpleScheduleBuilder.simpleSchedule()
                    .withIntervalInMilliseconds(CHECK_INTERVAL.toMillis())
                    .repeatForever()
                    .withMisfireHandlingInstructionNextWithRemainingCount())
            .build();
    scheduler.scheduleJob(jobDetail, trigger);
    LOGGER.info(
        "Tenant: {}, Provider: {}, a retry run is in progress, the regular run starts after it",
        tenantId,
        providerId);
  }

  @Override
  public void execute(final JobExecutionContext context) throws JobExecutionException {
    try {
      tryStart(context.getScheduler());
    } catch (SchedulerException e) {
      throw new JobExecutionException(e);
    }
  }

  /**
   * Starts the regular run once the provider is free, otherwise it does nothing and checks again on
   * the next fire.
   *
   * @param scheduler the Quartz scheduler
   * @throws SchedulerException if the job store can't be accessed
   */
  void tryStart(final Scheduler scheduler) throws SchedulerException {
    final var tenantId = getTenantId();
    final var providerId = getProviderId();
    if (scheduler.checkExists(new JobKey(providerId, tenantId))) {
      return;
    }

    // Delete this job first, otherwise the regular start rejects the run because of its key
    scheduler.deleteJob(startJobKey(tenantId, providerId));
    try {
      SchedulingUtil.scheduleProviderJob(scheduler, tenantId, providerId);
      LOGGER.info("Tenant: {}, Provider: {}, deferred regular run scheduled", tenantId, providerId);
    } catch (SchedulerException e) {
      LOGGER.error(
          "Tenant: {}, Provider: {}, deferred regular run not scheduled: {}",
          tenantId,
          providerId,
          e.getMessage());
    }
  }
}
