package org.olf.erm.usage.harvester.periodic;

import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_RETRY_ITEMS;

import java.util.Date;
import java.util.Properties;
import java.util.UUID;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.TriggerKey;
import org.quartz.impl.StdSchedulerFactory;
import org.quartz.simpl.RAMJobStore;
import org.quartz.simpl.SimpleThreadPool;
import org.quartz.spi.OperableTrigger;

/** Creates Quartz schedulers for tests. */
final class TestSchedulers {

  /**
   * @return a new scheduler with its own in-memory job store. It is not started, so no job fires;
   *     tests only inspect what was stored. Shut it down after the test.
   */
  static Scheduler newUnstartedScheduler() throws SchedulerException {
    final var properties = new Properties();
    properties.setProperty(
        StdSchedulerFactory.PROP_SCHED_INSTANCE_NAME, "test-" + UUID.randomUUID());
    properties.setProperty(StdSchedulerFactory.PROP_JOB_STORE_CLASS, RAMJobStore.class.getName());
    properties.setProperty(
        StdSchedulerFactory.PROP_THREAD_POOL_CLASS, SimpleThreadPool.class.getName());
    properties.setProperty("org.quartz.threadPool.threadCount", "1");
    return new StdSchedulerFactory(properties).getScheduler();
  }

  /**
   * @return the trigger of the job's retry run, i.e. the one that carries retry items
   * @throws AssertionError if the job has no retry run
   */
  static Trigger retryRunTrigger(final Scheduler scheduler, final JobKey jobKey)
      throws SchedulerException {
    return scheduler.getTriggersOfJob(jobKey).stream()
        .filter(trigger -> trigger.getJobDataMap().containsKey(DATAKEY_RETRY_ITEMS))
        .findFirst()
        .orElseThrow(() -> new AssertionError("No retry run for " + jobKey));
  }

  /**
   * Makes the trigger look like the trigger of a run in progress: it has fired, but is still
   * stored. The scheduler of these tests never fires a trigger itself.
   */
  static void markFired(final Scheduler scheduler, final TriggerKey triggerKey)
      throws SchedulerException {
    final var trigger = (OperableTrigger) scheduler.getTrigger(triggerKey);
    trigger.setPreviousFireTime(new Date());
    scheduler.rescheduleJob(triggerKey, trigger);
  }

  private TestSchedulers() {}
}
