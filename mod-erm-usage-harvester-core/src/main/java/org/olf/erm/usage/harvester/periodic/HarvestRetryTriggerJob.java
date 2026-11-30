package org.olf.erm.usage.harvester.periodic;

import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fires once, when a provider's parked items are due (see {@link SchedulingUtil#scheduleRetryJob}),
 * deletes its own job and starts a retry run of {@link HarvestProviderJob} with all of them. It
 * never harvests itself and finishes in milliseconds.
 *
 * <p>If the provider is busy (a run is in progress or a regular run is pending), the items are
 * dropped: that run fetches their months anyway, and dropped retries aren't counted.
 */
public class HarvestRetryTriggerJob extends AbstractHarvestJob {

  private static final Logger LOGGER = LoggerFactory.getLogger(HarvestRetryTriggerJob.class);

  @Override
  public void execute(final JobExecutionContext context) throws JobExecutionException {
    try {
      trigger(context.getScheduler());
    } catch (SchedulerException e) {
      throw new JobExecutionException(e);
    }
  }

  /**
   * Deletes the retry job and starts the retry run, or drops the items if the provider is busy.
   *
   * @param scheduler the Quartz scheduler
   * @throws SchedulerException if the job store can't be accessed
   */
  void trigger(final Scheduler scheduler) throws SchedulerException {
    final var tenantId = getTenantId();
    final var providerId = getProviderId();
    final var items = getRetryItems();
    scheduler.deleteJob(SchedulingUtil.retryJobKey(tenantId, providerId));

    if (scheduler.checkExists(HarvestDeferredStartJob.startJobKey(tenantId, providerId))
        || scheduler.checkExists(new JobKey(providerId, tenantId))) {
      LOGGER.info(
          "Tenant: {}, Provider: {}, provider is busy, dropping {} retry item(s)",
          tenantId,
          providerId,
          items.size());
      return;
    }

    try {
      SchedulingUtil.scheduleProviderJob(scheduler, tenantId, providerId, items);
      LOGGER.info(
          "Tenant: {}, Provider: {}, retry run with {} item(s) scheduled",
          tenantId,
          providerId,
          items.size());
    } catch (SchedulerException e) {
      // A run has started meanwhile
      LOGGER.info(
          "Tenant: {}, Provider: {}, provider is busy, dropping {} retry item(s): {}",
          tenantId,
          providerId,
          items.size(),
          e.getMessage());
    }
  }
}
