package org.olf.erm.usage.harvester.periodic;

import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.ObjectAlreadyExistsException;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fires once, when the items a run has deferred are due (see {@link
 * SchedulingUtil#scheduleRetryJob}), and starts a retry run of {@link HarvestProviderJob} with all
 * of them. It never harvests itself. Quartz deletes it after it has fired.
 *
 * <p>If the provider is busy (its job exists, i.e. a run is in progress or waiting to start), the
 * items are dropped and the event is logged.
 */
public class HarvestRetryJob extends AbstractHarvestJob {

  private static final Logger LOGGER = LoggerFactory.getLogger(HarvestRetryJob.class);

  @Override
  public void execute(final JobExecutionContext context) throws JobExecutionException {
    try {
      startRetryRun(context.getScheduler());
    } catch (SchedulerException | RuntimeException e) {
      throw new JobExecutionException(e);
    }
  }

  /**
   * Starts the retry run, or drops the items if the provider is busy.
   *
   * @param scheduler the Quartz scheduler
   * @throws SchedulerException if the job store can't be accessed
   */
  void startRetryRun(final Scheduler scheduler) throws SchedulerException {
    final var tenantId = getTenantId();
    final var providerId = getProviderId();
    final var initialItems = getInitialItems();

    if (!scheduler.checkExists(SchedulingUtil.retryJobKey(tenantId, providerId))) {
      // deleted while this job ran, because the tenant was disabled
      LOGGER.info(
          "Tenant: {}, Provider: {}, retry job was deleted, {} item(s) dropped",
          tenantId,
          providerId,
          initialItems.items().size());
      return;
    }

    if (scheduler.checkExists(new JobKey(providerId, tenantId))) {
      logDropped(tenantId, providerId, initialItems.items().size());
      return;
    }

    try {
      SchedulingUtil.scheduleProviderJob(scheduler, tenantId, providerId, initialItems);
      LOGGER.info(
          "Tenant: {}, Provider: {}, retry run with {} item(s) scheduled",
          tenantId,
          providerId,
          initialItems.items().size());
    } catch (ObjectAlreadyExistsException e) {
      // a run has started meanwhile
      logDropped(tenantId, providerId, initialItems.items().size());
    } catch (SchedulerException e) {
      LOGGER.error("Tenant: {}, Provider: {}, received error: {}", tenantId, providerId, e);
    }
  }

  private static void logDropped(final String tenantId, final String providerId, final int count) {
    LOGGER.info(
        "Tenant: {}, Provider: {}, provider is busy, dropping {} retry item(s)",
        tenantId,
        providerId,
        count);
  }
}
