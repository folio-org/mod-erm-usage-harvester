package org.olf.erm.usage.harvester.periodic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_RETRY_COUNT;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_RETRY_ITEMS;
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

/** Tests the retry scheduling of {@link SchedulingUtil} */
class SchedulingUtilRetryTest {

  private static final String TENANT = "tenant";
  private static final String PROVIDER = "provider";
  private static final JobKey PROVIDER_JOB_KEY = new JobKey(PROVIDER, TENANT);
  private static final JobKey RETRY_JOB_KEY = SchedulingUtil.retryJobKey(TENANT, PROVIDER);
  private static final JobKey START_JOB_KEY = HarvestDeferredStartJob.startJobKey(TENANT, PROVIDER);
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
    SchedulingUtil.scheduleProviderJob(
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
  void testRegularRunIsRejectedWhileARegularRunIsInProgress() throws SchedulerException {
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    assertThatThrownBy(() -> SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER))
        .isInstanceOf(SchedulerException.class);
    assertThat(scheduler.checkExists(START_JOB_KEY)).isFalse();
  }

  @Test
  void testRegularRunWaitsForARetryRunInProgress() throws SchedulerException {
    scheduleRetryRun();

    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    assertThat(scheduler.checkExists(START_JOB_KEY))
        .as("... the regular run waits for the retry run")
        .isTrue();
    assertThat(SchedulingUtil.isRetryRun(scheduler.getJobDetail(PROVIDER_JOB_KEY)))
        .as("... the retry run isn't touched")
        .isTrue();
  }

  @Test
  void testRegularRunIsRejectedWhileOneIsWaiting() throws SchedulerException {
    scheduleRetryRun();
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    assertThatThrownBy(() -> SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER))
        .isInstanceOf(SchedulerException.class);
  }

  @Test
  void testRegularRunKeepsAWaitingRetryJob() throws SchedulerException {
    SchedulingUtil.scheduleRetryJob(
        scheduler, TENANT, PROVIDER, deferred(Instant.now().plusSeconds(3600), ITEM_1));

    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    assertThat(scheduler.checkExists(PROVIDER_JOB_KEY)).isTrue();
    assertThat(scheduler.checkExists(RETRY_JOB_KEY)).isTrue();
  }

  @Test
  void testTenantHarvestIsNotBlockedByRetries() throws SchedulerException {
    SchedulingUtil.scheduleRetryJob(
        scheduler, TENANT, PROVIDER, deferred(Instant.now().plusSeconds(3600), ITEM_1));
    SchedulingUtil.scheduleProviderJob(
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
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);

    SchedulingUtil.deleteAllJobs(scheduler, TENANT);

    assertThat(scheduler.checkExists(new JobKey(PERIODIC_JOB_KEY, TENANT))).isFalse();
    assertThat(scheduler.checkExists(RETRY_JOB_KEY)).isFalse();
    assertThat(scheduler.checkExists(START_JOB_KEY)).isFalse();
    assertThat(scheduler.checkExists(PROVIDER_JOB_KEY))
        .as("... the run in progress isn't stopped")
        .isTrue();
  }
}
