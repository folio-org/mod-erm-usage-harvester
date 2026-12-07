package org.olf.erm.usage.harvester.periodic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_RETRY_COUNT;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_RETRY_ITEMS;

import java.time.Duration;
import java.time.Instant;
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
    // the retry job that runs in these tests: it is stored while it runs
    SchedulingUtil.scheduleRetryJob(
        scheduler,
        TENANT,
        PROVIDER,
        new FetchItemBatch(ITEMS, 3, Instant.now().plus(Duration.ofHours(1))));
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

    assertThat(scheduler.getJobDetail(PROVIDER_JOB_KEY).getJobClass())
        .isEqualTo(HarvestProviderJob.class);
    final var data = TestSchedulers.retryRunTrigger(scheduler, PROVIDER_JOB_KEY).getJobDataMap();
    assertThat(RetryItemsCodec.decode(data.getString(DATAKEY_RETRY_ITEMS)))
        .as("... the retry run harvests the retry items")
        .containsExactlyElementsOf(ITEMS);
    assertThat(data.getInt(DATAKEY_RETRY_COUNT)).isEqualTo(3);
  }

  @Test
  void testDropsItemsIfTheRetryJobWasDeleted() throws SchedulerException {
    // e.g. the tenant was disabled while the retry job ran
    scheduler.deleteJob(SchedulingUtil.retryJobKey(TENANT, PROVIDER));

    createJob().startRetryRun(scheduler);

    assertThat(scheduler.checkExists(PROVIDER_JOB_KEY))
        .as("... no retry run was started")
        .isFalse();
  }

  @Test
  void testRetryItemsThatCannotBeDecodedStartNoRetryRun() throws SchedulerException {
    final var job = createJob();
    job.setRetryItems("not json");

    assertThatThrownBy(() -> job.startRetryRun(scheduler))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(scheduler.checkExists(PROVIDER_JOB_KEY))
        .as("... no retry run was started")
        .isFalse();
  }

  @Test
  void testDropsItemsWhileARegularRunIsInProgress() throws SchedulerException {
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    createJob().startRetryRun(scheduler);

    assertThat(scheduler.getTriggersOfJob(PROVIDER_JOB_KEY))
        .as("... the regular run in progress is left as it is")
        .singleElement()
        .satisfies(
            trigger ->
                assertThat(trigger.getKey())
                    .isEqualTo(SchedulingUtil.regularTriggerKey(TENANT, PROVIDER)));
  }

  @Test
  void testDropsItemsWhileAnotherRetryRunIsInProgress() throws SchedulerException {
    final var otherItems = List.of(new FetchItem("DR", "2025-02-01", "2025-02-28"));
    SchedulingUtil.scheduleProviderJob(
        scheduler, TENANT, PROVIDER, new FetchItemBatch(otherItems, 1, null));

    createJob().startRetryRun(scheduler);

    assertThat(scheduler.getTriggersOfJob(PROVIDER_JOB_KEY)).hasSize(1);
    assertThat(
            RetryItemsCodec.decode(
                TestSchedulers.retryRunTrigger(scheduler, PROVIDER_JOB_KEY)
                    .getJobDataMap()
                    .getString(DATAKEY_RETRY_ITEMS)))
        .containsExactlyElementsOf(otherItems);
  }
}
