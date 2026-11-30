package org.olf.erm.usage.harvester.periodic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_PROVIDER_ID;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_RETRY_ITEMS;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_TENANT;
import static org.olf.erm.usage.harvester.periodic.SchedulingUtil.MIN_RETRY_DELAY;
import static org.olf.erm.usage.harvester.periodic.SchedulingUtil.retryJobKey;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.worker.WorkerVerticle.ParkedItem;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.SimpleTrigger;
import org.quartz.Trigger;
import org.quartz.TriggerKey;

/** Test class for the retry job handling of {@link SchedulingUtil} */
class SchedulingUtilRetryTest {

  private static final String TENANT = "tenant";
  private static final String PROVIDER = "provider";
  private static final Instant NOW = Instant.parse("2025-02-01T10:00:00Z");
  private static final FetchItem JAN = new FetchItem("TR", "2025-01-01", "2025-01-31");
  private static final FetchItem FEB = new FetchItem("TR", "2025-02-01", "2025-02-28");

  private Scheduler scheduler;

  @BeforeEach
  void setUp() throws SchedulerException {
    scheduler = TestSchedulers.newUnstartedScheduler();
  }

  @AfterEach
  void tearDown() throws SchedulerException {
    scheduler.shutdown();
  }

  private static ParkedItem parked(final FetchItem item, final int retryCount, final Instant due) {
    return new ParkedItem(item, retryCount, due, "reason");
  }

  private void park(final String tenantId, final String providerId, final List<ParkedItem> items) {
    SchedulingUtil.scheduleRetryJob(scheduler, tenantId, providerId, items);
  }

  @Test
  void testRetryAtIsTheLatestDueTime() {
    final var items =
        List.of(
            parked(JAN, 1, NOW.plus(Duration.ofMinutes(30))),
            parked(FEB, 1, NOW.plus(Duration.ofMinutes(60))));

    assertThat(SchedulingUtil.retryAt(items, NOW))
        .as("... all items are due then, whatever the gap between them")
        .isEqualTo(NOW.plus(Duration.ofMinutes(60)));
  }

  @Test
  void testRetryAtWaitsTheMinimumDelay() {
    final var items = List.of(parked(JAN, 1, NOW.minusSeconds(10)), parked(FEB, 1, NOW));

    assertThat(SchedulingUtil.retryAt(items, NOW))
        .as("... items that are due already wait the minimum delay")
        .isEqualTo(NOW.plus(MIN_RETRY_DELAY));
  }

  @Test
  void testScheduleRetryJob() throws SchedulerException {
    // Quartz keeps the start time in milliseconds
    final var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    final var early = now.plus(Duration.ofMinutes(30));
    final var late = now.plus(Duration.ofMinutes(60));
    final var items = List.of(parked(JAN, 1, late), parked(FEB, 2, early));

    park(TENANT, PROVIDER, items);

    final var jobKey = retryJobKey(TENANT, PROVIDER);
    final var jobDetail = scheduler.getJobDetail(jobKey);
    assertThat(jobDetail).as("... a retry job exists").isNotNull();
    assertThat(jobKey.getGroup()).isEqualTo(TENANT);
    assertThat(jobDetail.getJobClass()).isEqualTo(HarvestRetryTriggerJob.class);
    assertThat(jobDetail.getJobDataMap().getString(DATAKEY_TENANT)).isEqualTo(TENANT);
    assertThat(jobDetail.getJobDataMap().getString(DATAKEY_PROVIDER_ID)).isEqualTo(PROVIDER);
    assertThat(retryItems()).as("... with all items").containsExactlyElementsOf(items);
    assertThat(trigger().getStartTime().toInstant())
        .as("... the trigger fires when the last item is due")
        .isEqualTo(late);
    assertThat(trigger())
        .as("... and fires only once")
        .isInstanceOfSatisfying(SimpleTrigger.class, t -> assertThat(t.getRepeatCount()).isZero());
  }

  @Test
  void testScheduleRetryJobReplacesAnExistingOne() throws SchedulerException {
    final var due = Instant.now().plus(Duration.ofMinutes(30));
    park(TENANT, PROVIDER, List.of(parked(JAN, 1, due)));

    park(TENANT, PROVIDER, List.of(parked(FEB, 2, due)));

    assertThat(retryItems())
        .as("... only the new items are kept")
        .containsExactly(parked(FEB, 2, due));
    assertThat(scheduler.getTriggersOfJob(retryJobKey(TENANT, PROVIDER))).hasSize(1);
  }

  @Test
  void testScheduleRetryJobWithoutItems() throws SchedulerException {
    park(TENANT, PROVIDER, List.of());

    assertThat(scheduler.checkExists(retryJobKey(TENANT, PROVIDER))).isFalse();
  }

  @Test
  void testScheduleRetryJobDoesNotThrow() throws SchedulerException {
    final var items = List.of(parked(JAN, 1, NOW));
    scheduler.shutdown();

    assertThatCode(() -> park(TENANT, PROVIDER, items))
        .as("... the failure is only logged")
        .doesNotThrowAnyException();
  }

  @Test
  void testDeleteRetryJob() throws SchedulerException {
    park(TENANT, PROVIDER, List.of(parked(JAN, 1, NOW)));

    SchedulingUtil.deleteRetryJob(scheduler, TENANT, PROVIDER);

    assertThat(scheduler.checkExists(retryJobKey(TENANT, PROVIDER))).isFalse();
  }

  @Test
  void testDeleteRetryJobWithoutRetryJob() {
    assertThatCode(() -> SchedulingUtil.deleteRetryJob(scheduler, TENANT, PROVIDER))
        .doesNotThrowAnyException();
  }

  @Test
  void testDeleteRetryJobs() throws SchedulerException {
    park(TENANT, PROVIDER, List.of(parked(JAN, 1, NOW)));
    park(TENANT, "other", List.of(parked(JAN, 1, NOW)));
    park("otherTenant", PROVIDER, List.of(parked(JAN, 1, NOW)));
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, "running", List.of());

    SchedulingUtil.deleteRetryJobs(scheduler, TENANT);

    assertThat(scheduler.checkExists(retryJobKey(TENANT, PROVIDER))).isFalse();
    assertThat(scheduler.checkExists(retryJobKey(TENANT, "other"))).isFalse();
    assertThat(scheduler.checkExists(retryJobKey("otherTenant", PROVIDER)))
        .as("... another tenant's retry job is kept")
        .isTrue();
    assertThat(scheduler.checkExists(new JobKey("running", TENANT)))
        .as("... provider jobs are kept")
        .isTrue();
  }

  @Test
  void testIsRetryJobKey() {
    assertThat(SchedulingUtil.isRetryJobKey(retryJobKey(TENANT, PROVIDER))).isTrue();
    assertThat(SchedulingUtil.isRetryJobKey(new JobKey(PROVIDER, TENANT))).isFalse();
  }

  @Test
  void testIsRetryRun() throws SchedulerException {
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, "retry", List.of(parked(JAN, 1, NOW)));
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, "regular");

    assertThat(SchedulingUtil.isRetryRun(scheduler.getJobDetail(new JobKey("retry", TENANT))))
        .isTrue();
    assertThat(SchedulingUtil.isRetryRun(scheduler.getJobDetail(new JobKey("regular", TENANT))))
        .isFalse();
    assertThat(SchedulingUtil.isRetryRun(null)).isFalse();
  }

  private List<ParkedItem> retryItems() throws SchedulerException {
    return RetryItemsCodec.decode(
        scheduler
            .getJobDetail(retryJobKey(TENANT, PROVIDER))
            .getJobDataMap()
            .getString(DATAKEY_RETRY_ITEMS));
  }

  private Trigger trigger() throws SchedulerException {
    final var key = retryJobKey(TENANT, PROVIDER);
    return scheduler.getTrigger(new TriggerKey(key.getName(), key.getGroup()));
  }
}
