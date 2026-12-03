package org.olf.erm.usage.harvester.periodic;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.worker.FetchItemBatch;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;

/** Test class for {@link HarvestDeferredStartJob} */
class HarvestDeferredStartJobTest {

  private static final String TENANT = "tenant";
  private static final String PROVIDER = "provider";
  private static final JobKey PROVIDER_JOB_KEY = new JobKey(PROVIDER, TENANT);
  private static final JobKey START_JOB_KEY = HarvestDeferredStartJob.startJobKey(TENANT, PROVIDER);

  private Scheduler scheduler;

  @BeforeEach
  void setUp() throws SchedulerException {
    scheduler = TestSchedulers.newUnstartedScheduler();
    // a retry run is in progress, and a regular run was requested meanwhile
    SchedulingUtil.scheduleProviderJob(
        scheduler,
        TENANT,
        PROVIDER,
        new FetchItemBatch(List.of(new FetchItem("TR", "2025-01-01", "2025-01-31")), 1, null));
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER);
  }

  @AfterEach
  void tearDown() throws SchedulerException {
    scheduler.shutdown();
  }

  private static HarvestDeferredStartJob createJob() {
    final var job = new HarvestDeferredStartJob();
    job.setTenantId(TENANT);
    job.setProviderId(PROVIDER);
    return job;
  }

  @Test
  void testWaitsWhileTheRetryRunIsInProgress() throws SchedulerException {
    createJob().tryStart(scheduler);

    assertThat(scheduler.checkExists(START_JOB_KEY)).as("... it keeps waiting").isTrue();
    assertThat(SchedulingUtil.isRetryRun(scheduler.getJobDetail(PROVIDER_JOB_KEY)))
        .as("... the retry run isn't touched")
        .isTrue();
  }

  @Test
  void testStartsTheRegularRunOnceTheRetryRunIsOver() throws SchedulerException {
    scheduler.deleteJob(PROVIDER_JOB_KEY);

    createJob().tryStart(scheduler);

    assertThat(scheduler.checkExists(START_JOB_KEY)).as("... it's done").isFalse();
    final var jobDetail = scheduler.getJobDetail(PROVIDER_JOB_KEY);
    assertThat(jobDetail).as("... a provider run was scheduled").isNotNull();
    assertThat(SchedulingUtil.isRetryRun(jobDetail)).as("... a regular one").isFalse();
  }
}
