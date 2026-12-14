package org.olf.erm.usage.harvester.periodic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_JOB_ID;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_RETRY_COUNT;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_RETRY_ITEMS;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_TIMESTAMP;
import static org.olf.erm.usage.harvester.periodic.SchedulingUtil.MIN_RETRY_DELAY;
import static org.olf.erm.usage.harvester.periodic.SchedulingUtil.PERIODIC_JOB_KEY;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import org.folio.rest.jaxrs.model.PeriodicConfig;
import org.folio.rest.jaxrs.model.PeriodicConfig.PeriodicInterval;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.worker.FetchItemBatch;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.TriggerKey;

/** Tests the retry scheduling of {@link SchedulingUtil} */
class SchedulingUtilRetryTest {

  private static final String TENANT = "tenant";
  private static final String PROVIDER = "provider";
  private static final JobKey PROVIDER_JOB_KEY = new JobKey(PROVIDER, TENANT);
  private static final JobKey RETRY_JOB_KEY = SchedulingUtil.retryJobKey(TENANT, PROVIDER);
  private static final TriggerKey REGULAR_TRIGGER_KEY =
      SchedulingUtil.regularTriggerKey(TENANT, PROVIDER);
  private static final FetchItem ITEM_1 = new FetchItem("TR", "2025-01-01", "2025-01-31");
  private static final FetchItem ITEM_2 = new FetchItem("DR", "2025-02-01", "2025-02-28");

  private Scheduler scheduler;

  @BeforeEach
  void setUp() throws SchedulerException {
    scheduler = TestSchedulers.newUnstartedScheduler();
  }

  @AfterEach
  void tearDown() throws SchedulerException {
    scheduler.shutdown();
  }

  private static FetchItemBatch deferred(final Instant dueAt, final FetchItem... items) {
    return new FetchItemBatch(List.of(items), 2, dueAt);
  }

  private void scheduleRetryRun() throws SchedulerException {
    SchedulingUtil.scheduleRetryRun(
        scheduler, TENANT, PROVIDER, new FetchItemBatch(List.of(ITEM_1), 1, null));
  }

  private Instant retryJobFireTime() throws SchedulerException {
    return scheduler.getTriggersOfJob(RETRY_JOB_KEY).getFirst().getStartTime().toInstant();
  }

  @Test
  void testScheduleRetryJobDoesNothingWithoutItems() throws SchedulerException {
    SchedulingUtil.scheduleRetryJob(scheduler, TENANT, PROVIDER, FetchItemBatch.of(List.of(), 0));

    assertThat(scheduler.checkExists(RETRY_JOB_KEY)).isFalse();
  }

  @Test
  void testScheduleRetryJobFiresWhenTheItemsAreDue() throws SchedulerException {
    final var dueAt = Instant.now().plus(Duration.ofHours(2)).truncatedTo(ChronoUnit.MILLIS);

    SchedulingUtil.scheduleRetryJob(scheduler, TENANT, PROVIDER, deferred(dueAt, ITEM_1, ITEM_2));

    final var jobDetail = scheduler.getJobDetail(RETRY_JOB_KEY);
    assertThat(jobDetail.getJobClass()).isEqualTo(HarvestRetryJob.class);
    assertThat(RetryItemsCodec.decode(jobDetail.getJobDataMap().getString(DATAKEY_RETRY_ITEMS)))
        .as("... all items are retried together")
        .containsExactly(ITEM_1, ITEM_2);
    assertThat(jobDetail.getJobDataMap().getInt(DATAKEY_RETRY_COUNT)).isEqualTo(2);
    assertThat(retryJobFireTime()).isEqualTo(dueAt);
  }

  @Test
  void testRetryAtIsNotBeforeTheMinimumDelay() {
    final var now = Instant.now();

    assertThat(SchedulingUtil.retryAt(now.minusSeconds(60), now))
        .isEqualTo(now.plus(MIN_RETRY_DELAY));
  }

  @Test
  void testRetryAtIsWhenTheItemsAreDue() {
    final var now = Instant.now();
    final var dueAt = now.plus(Duration.ofHours(1));

    assertThat(SchedulingUtil.retryAt(dueAt, now)).isEqualTo(dueAt);
  }

  @Test
  void testScheduleRetryJobReplacesAnExistingOne() throws SchedulerException {
    final var now = Instant.now();
    SchedulingUtil.scheduleRetryJob(
        scheduler, TENANT, PROVIDER, deferred(now.plus(Duration.ofHours(1)), ITEM_1));

    SchedulingUtil.scheduleRetryJob(
        scheduler, TENANT, PROVIDER, deferred(now.plus(Duration.ofHours(1)), ITEM_2));

    assertThat(
            RetryItemsCodec.decode(
                scheduler
                    .getJobDetail(RETRY_JOB_KEY)
                    .getJobDataMap()
                    .getString(DATAKEY_RETRY_ITEMS)))
        .containsExactly(ITEM_2);
  }

  @Test
  void testRegularRunKeepsItsDataInTheTrigger() throws SchedulerException {
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    final var jobDetail = scheduler.getJobDetail(PROVIDER_JOB_KEY);
    assertThat(jobDetail.isConcurrentExectionDisallowed())
        .as("... Quartz never runs the provider job twice at the same time")
        .isTrue();
    assertThat(jobDetail.getJobDataMap()).doesNotContainKeys(DATAKEY_JOB_ID, DATAKEY_TIMESTAMP);
    assertThat(scheduler.getTrigger(REGULAR_TRIGGER_KEY).getJobDataMap())
        .containsKeys(DATAKEY_JOB_ID, DATAKEY_TIMESTAMP)
        .doesNotContainKey(DATAKEY_RETRY_ITEMS);
    assertThat(SchedulingUtil.isRetryRunOnly(scheduler, PROVIDER_JOB_KEY)).isFalse();
  }

  @Test
  void testRetryRunKeepsItsDataInTheTrigger() throws SchedulerException {
    scheduleRetryRun();

    assertThat(scheduler.getJobDetail(PROVIDER_JOB_KEY).getJobDataMap())
        .doesNotContainKeys(DATAKEY_RETRY_ITEMS, DATAKEY_RETRY_COUNT, DATAKEY_JOB_ID);
    final var data = TestSchedulers.retryRunTrigger(scheduler, PROVIDER_JOB_KEY).getJobDataMap();
    assertThat(RetryItemsCodec.decode(data.getString(DATAKEY_RETRY_ITEMS))).containsExactly(ITEM_1);
    assertThat(data.getInt(DATAKEY_RETRY_COUNT)).isEqualTo(1);
    assertThat(data).containsKeys(DATAKEY_JOB_ID, DATAKEY_TIMESTAMP);
    assertThat(scheduler.checkExists(REGULAR_TRIGGER_KEY)).isFalse();
    assertThat(SchedulingUtil.isRetryRunOnly(scheduler, PROVIDER_JOB_KEY)).isTrue();
  }

  @Test
  void testRegularRunIsRejectedWhileARegularRunIsInProgress() throws SchedulerException {
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    assertThatThrownBy(() -> SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER))
        .isInstanceOf(SchedulerException.class);
    assertThat(scheduler.getTriggersOfJob(PROVIDER_JOB_KEY)).hasSize(1);
  }

  @Test
  void testRegularRunWaitsForARetryRunInProgress() throws SchedulerException {
    scheduleRetryRun();
    final var retryRunJobId =
        TestSchedulers.retryRunTrigger(scheduler, PROVIDER_JOB_KEY)
            .getJobDataMap()
            .getString(DATAKEY_JOB_ID);

    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    assertThat(scheduler.getTriggersOfJob(PROVIDER_JOB_KEY))
        .as("... the regular run is a second trigger of the retry run's job")
        .hasSize(2);
    final var regularData = scheduler.getTrigger(REGULAR_TRIGGER_KEY).getJobDataMap();
    assertThat(regularData)
        .as("... the regular run doesn't get the retry items")
        .doesNotContainKeys(DATAKEY_RETRY_ITEMS, DATAKEY_RETRY_COUNT);
    assertThat(regularData.getString(DATAKEY_JOB_ID))
        .as("... the regular run gets a job info of its own")
        .isNotEqualTo(retryRunJobId);
    assertThat(
            RetryItemsCodec.decode(
                TestSchedulers.retryRunTrigger(scheduler, PROVIDER_JOB_KEY)
                    .getJobDataMap()
                    .getString(DATAKEY_RETRY_ITEMS)))
        .as("... the retry run isn't touched")
        .containsExactly(ITEM_1);
    assertThat(SchedulingUtil.isRetryRunOnly(scheduler, PROVIDER_JOB_KEY)).isFalse();
  }

  @Test
  void testRegularRunIsRejectedWhileOneIsWaiting() throws SchedulerException {
    scheduleRetryRun();
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    assertThatThrownBy(() -> SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER))
        .isInstanceOf(SchedulerException.class);
  }

  @Test
  void testScheduledRegularRunKeepsTheWaitingRetryJob() throws SchedulerException {
    SchedulingUtil.scheduleRetryJob(
        scheduler, TENANT, PROVIDER, deferred(Instant.now().plusSeconds(3600), ITEM_1));

    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    assertThat(scheduler.checkExists(PROVIDER_JOB_KEY)).isTrue();
    assertThat(scheduler.checkExists(RETRY_JOB_KEY))
        .as("... the regular run deletes it when it starts")
        .isTrue();
  }

  @Test
  void testDeleteRetryJob() throws SchedulerException {
    SchedulingUtil.scheduleRetryJob(
        scheduler, TENANT, PROVIDER, deferred(Instant.now().plusSeconds(3600), ITEM_1));

    SchedulingUtil.deleteRetryJob(scheduler, TENANT, PROVIDER);

    assertThat(scheduler.checkExists(RETRY_JOB_KEY)).isFalse();
    assertThatCode(() -> SchedulingUtil.deleteRetryJob(scheduler, TENANT, PROVIDER))
        .as("... and nothing happens without one")
        .doesNotThrowAnyException();
  }

  @Test
  void testRejectedRegularRunKeepsTheWaitingRetryJob() throws SchedulerException {
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);
    SchedulingUtil.scheduleRetryJob(
        scheduler, TENANT, PROVIDER, deferred(Instant.now().plusSeconds(3600), ITEM_1));

    assertThatThrownBy(() -> SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER))
        .isInstanceOf(SchedulerException.class);
    assertThat(scheduler.checkExists(RETRY_JOB_KEY)).isTrue();
  }

  @Test
  void testTenantHarvestIsNotBlockedByRetries() throws SchedulerException {
    SchedulingUtil.scheduleRetryJob(
        scheduler, TENANT, PROVIDER, deferred(Instant.now().plusSeconds(3600), ITEM_1));
    SchedulingUtil.scheduleRetryRun(
        scheduler, TENANT, "other-provider", new FetchItemBatch(List.of(ITEM_1), 1, null));

    SchedulingUtil.scheduleTenantJob(scheduler, TENANT);

    assertThat(scheduler.checkExists(new JobKey(SchedulingUtil.TENANT_JOB_KEY, TENANT))).isTrue();
  }

  @Test
  void testTenantHarvestIsBlockedByAWaitingRegularRun() throws SchedulerException {
    scheduleRetryRun();
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    assertThatThrownBy(() -> SchedulingUtil.scheduleTenantJob(scheduler, TENANT))
        .isInstanceOf(SchedulerException.class);
  }

  @Test
  void testDeleteAllJobs() throws SchedulerException {
    SchedulingUtil.createOrUpdateJob(
        scheduler,
        new PeriodicConfig()
            .withStartAt(Date.from(Instant.now()))
            .withPeriodicInterval(PeriodicInterval.DAILY),
        TENANT);
    SchedulingUtil.scheduleRetryJob(
        scheduler, TENANT, PROVIDER, deferred(Instant.now().plusSeconds(3600), ITEM_1));
    scheduleRetryRun();
    final var retryRunTriggerKey =
        TestSchedulers.retryRunTrigger(scheduler, PROVIDER_JOB_KEY).getKey();
    TestSchedulers.markFired(scheduler, retryRunTriggerKey);
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);
    final var regularRunJobId =
        scheduler.getTrigger(REGULAR_TRIGGER_KEY).getJobDataMap().getString(DATAKEY_JOB_ID);

    final var removedJobIds = SchedulingUtil.deleteAllJobs(scheduler, TENANT);

    assertThat(removedJobIds)
        .as("... only the job info of the removed run is to be deleted")
        .containsExactly(regularRunJobId);
    assertThat(scheduler.checkExists(new JobKey(PERIODIC_JOB_KEY, TENANT))).isFalse();
    assertThat(scheduler.checkExists(RETRY_JOB_KEY)).isFalse();
    assertThat(scheduler.checkExists(PROVIDER_JOB_KEY))
        .as("... the provider job is deleted with its run in progress, which then stops")
        .isFalse();
    assertThat(scheduler.checkExists(REGULAR_TRIGGER_KEY))
        .as("... and with the regular run waiting for it")
        .isFalse();
  }

  @Test
  void testDeleteAllJobsRemovesTenantAndProviderRunsThatHaveNotStarted() throws SchedulerException {
    final var tenantJobKey = new JobKey(SchedulingUtil.TENANT_JOB_KEY, TENANT);
    SchedulingUtil.scheduleTenantJob(scheduler, TENANT);
    final var tenantJobId =
        scheduler.getJobDetail(tenantJobKey).getJobDataMap().getString(DATAKEY_JOB_ID);
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);
    SchedulingUtil.scheduleRetryRun(
        scheduler, TENANT, "other-provider", new FetchItemBatch(List.of(ITEM_1), 1, null));

    assertThat(SchedulingUtil.deleteAllJobs(scheduler, TENANT))
        .hasSize(3)
        .as("... the tenant job has its job ID in its job detail")
        .contains(tenantJobId);

    assertThat(scheduler.checkExists(PROVIDER_JOB_KEY)).isFalse();
    assertThat(scheduler.checkExists(new JobKey("other-provider", TENANT))).isFalse();
    assertThat(scheduler.checkExists(tenantJobKey)).isFalse();
  }

  @Test
  void testDeleteAllJobsDeletesAProviderJobInProgress() throws SchedulerException {
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);
    TestSchedulers.markFired(scheduler, REGULAR_TRIGGER_KEY);

    assertThat(SchedulingUtil.deleteAllJobs(scheduler, TENANT))
        .as("... the job info of the run in progress is kept, the run records its result")
        .isEmpty();

    assertThat(scheduler.checkExists(PROVIDER_JOB_KEY))
        .as("... the run in progress sees that its job is gone and stops")
        .isFalse();
  }
}
