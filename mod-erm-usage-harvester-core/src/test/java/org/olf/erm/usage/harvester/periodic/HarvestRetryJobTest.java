package org.olf.erm.usage.harvester.periodic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_RETRY_COUNT;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_RETRY_ITEMS;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.worker.FetchItemBatch;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;

/** Test class for {@link HarvestRetryJob} */
class HarvestRetryJobTest {

  private static final String TENANT = "tenant";
  private static final String PROVIDER = "provider";
  private static final JobKey PROVIDER_JOB_KEY = new JobKey(PROVIDER, TENANT);
  private static final List<FetchItem> ITEMS =
      List.of(new FetchItem("TR", "2025-01-01", "2025-01-31"));

  private Scheduler scheduler;

  @BeforeEach
  void setUp() throws SchedulerException {
    scheduler = TestSchedulers.newUnstartedScheduler();
  }

  @AfterEach
  void tearDown() throws SchedulerException {
    scheduler.shutdown();
  }

  private static HarvestRetryJob createJob() {
    final var job = new HarvestRetryJob();
    job.setTenantId(TENANT);
    job.setProviderId(PROVIDER);
    job.setRetryItems(RetryItemsCodec.encode(ITEMS));
    job.setRetryCount(3);
    return job;
  }

  @Test
  void testStartsRetryRunIfProviderIsFree() throws SchedulerException {
    createJob().startRetryRun(scheduler);

    final var jobDetail = scheduler.getJobDetail(PROVIDER_JOB_KEY);
    assertThat(jobDetail.getJobClass()).isEqualTo(HarvestProviderJob.class);
    assertThat(RetryItemsCodec.decode(jobDetail.getJobDataMap().getString(DATAKEY_RETRY_ITEMS)))
        .as("... the retry run harvests the retry items")
        .containsExactlyElementsOf(ITEMS);
    assertThat(jobDetail.getJobDataMap().getInt(DATAKEY_RETRY_COUNT)).isEqualTo(3);
  }

  @Test
  void testDropsItemsWhileARegularRunIsInProgress() throws SchedulerException {
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    createJob().startRetryRun(scheduler);

    assertThat(SchedulingUtil.isRetryRun(scheduler.getJobDetail(PROVIDER_JOB_KEY)))
        .as("... the regular run in progress is left as it is")
        .isFalse();
  }

  @Test
  void testDropsItemsWhileARegularRunIsWaiting() throws SchedulerException {
    HarvestDeferredStartJob.schedule(scheduler, TENANT, PROVIDER);

    createJob().startRetryRun(scheduler);

    assertThat(scheduler.checkExists(PROVIDER_JOB_KEY))
        .as("... no retry run takes the place of the waiting regular run")
        .isFalse();
  }

  @Test
  void testDropsItemsWhileAnotherRetryRunIsInProgress() throws SchedulerException {
    final var otherItems = List.of(new FetchItem("DR", "2025-02-01", "2025-02-28"));
    SchedulingUtil.scheduleProviderJob(
        scheduler, TENANT, PROVIDER, new FetchItemBatch(otherItems, 1, null));

    createJob().startRetryRun(scheduler);

    assertThat(
            RetryItemsCodec.decode(
                scheduler
                    .getJobDetail(PROVIDER_JOB_KEY)
                    .getJobDataMap()
                    .getString(DATAKEY_RETRY_ITEMS)))
        .containsExactlyElementsOf(otherItems);
  }
}
