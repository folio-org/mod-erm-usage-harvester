package org.olf.erm.usage.harvester.periodic;

import java.util.List;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.worker.FetchItemBatch;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.TriggerKey;

/** Gives tests outside this package access to the retry run scheduling. */
public final class RetryRunTestSupport {

  /**
   * Schedules a retry run of the provider, as a fired {@link HarvestRetryJob} does.
   *
   * @see SchedulingUtil#scheduleProviderJob(Scheduler, String, String, FetchItemBatch)
   */
  public static void scheduleRetryRun(
      Scheduler scheduler, String tenantId, String providerId, List<FetchItem> items)
      throws SchedulerException {
    SchedulingUtil.scheduleProviderJob(
        scheduler, tenantId, providerId, FetchItemBatch.of(items, 1));
  }

  /**
   * @see SchedulingUtil#regularTriggerKey(String, String)
   */
  public static TriggerKey regularTriggerKey(String tenantId, String providerId) {
    return SchedulingUtil.regularTriggerKey(tenantId, providerId);
  }

  /**
   * @see SchedulingUtil#retryJobKey(String, String)
   */
  public static JobKey retryJobKey(String tenantId, String providerId) {
    return SchedulingUtil.retryJobKey(tenantId, providerId);
  }

  private RetryRunTestSupport() {}
}
