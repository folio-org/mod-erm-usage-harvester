package org.olf.erm.usage.harvester.periodic;

import java.time.Duration;
import java.time.Instant;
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

  /**
   * @return the items the provider's retry job carries, with their retry count and, as due time,
   *     when the job fires; {@code null} if there is no retry job
   */
  public static FetchItemBatch retryJobItems(
      Scheduler scheduler, String tenantId, String providerId) throws SchedulerException {
    final var jobKey = SchedulingUtil.retryJobKey(tenantId, providerId);
    final var jobDetail = scheduler.getJobDetail(jobKey);
    if (jobDetail == null) {
      return null;
    }
    final var data = jobDetail.getJobDataMap();
    return new FetchItemBatch(
        RetryItemsCodec.decode(data.getString(AbstractHarvestJob.DATAKEY_RETRY_ITEMS)),
        data.getInt(AbstractHarvestJob.DATAKEY_RETRY_COUNT),
        scheduler.getTriggersOfJob(jobKey).getFirst().getStartTime().toInstant());
  }

  /**
   * Stores a retry job for the provider with one item, due in an hour, so it doesn't fire during a
   * test.
   *
   * @see SchedulingUtil#scheduleRetryJob(Scheduler, String, String, FetchItemBatch)
   */
  public static void scheduleRetryJob(Scheduler scheduler, String tenantId, String providerId) {
    SchedulingUtil.scheduleRetryJob(
        scheduler,
        tenantId,
        providerId,
        new FetchItemBatch(
            List.of(new FetchItem("TR", "2025-01-01", "2025-01-31")),
            1,
            Instant.now().plus(Duration.ofHours(1))));
  }

  private RetryRunTestSupport() {}
}
