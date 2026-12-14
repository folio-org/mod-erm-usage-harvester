package org.olf.erm.usage.harvester.periodic;

import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_JOB_ID;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_PROVIDER_ID;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_RETRY_COUNT;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_RETRY_ITEMS;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_TENANT;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_TIMESTAMP;
import static org.quartz.impl.matchers.GroupMatcher.jobGroupEquals;

import io.vertx.core.Context;
import io.vertx.core.Future;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.folio.rest.jaxrs.model.PeriodicConfig;
import org.olf.erm.usage.harvester.worker.FetchItemBatch;
import org.quartz.CronScheduleBuilder;
import org.quartz.DateBuilder;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.JobPersistenceException;
import org.quartz.ObjectAlreadyExistsException;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.SimpleScheduleBuilder;
import org.quartz.SimpleTrigger;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.quartz.TriggerKey;
import org.quartz.impl.StdSchedulerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SchedulingUtil {

  private static final Logger LOGGER = LoggerFactory.getLogger(SchedulingUtil.class);

  private static final String RETRY_KEY_PREFIX = "retry::";

  static final Duration MIN_RETRY_DELAY = Duration.ofSeconds(5);

  public static final String TENANT_JOB_KEY = "tenant";

  public static final String PERIODIC_JOB_KEY = "periodic";

  private static JobDetail createJobDetail(Class<? extends Job> jobClass, JobKey jobKey) {
    return JobBuilder.newJob(jobClass)
        .withIdentity(jobKey)
        .usingJobData(DATAKEY_TENANT, jobKey.getGroup())
        .usingJobData(DATAKEY_TIMESTAMP, Instant.now().toEpochMilli())
        .usingJobData(DATAKEY_JOB_ID, UUID.randomUUID().toString())
        .build();
  }

  /**
   * @return a provider job: it only carries the tenant and the provider. The data of a run is in
   *     the trigger that starts it (see {@link #newRunTrigger}), so a regular run waiting for a
   *     retry run of the same job doesn't get the retry run's items
   */
  private static JobDetail createProviderJobDetail(JobKey jobKey) {
    return JobBuilder.newJob(HarvestProviderJob.class)
        .withIdentity(jobKey)
        .usingJobData(DATAKEY_TENANT, jobKey.getGroup())
        .usingJobData(DATAKEY_PROVIDER_ID, jobKey.getName())
        .build();
  }

  /**
   * @return a builder for a one-shot trigger that starts a run of the provider job now, carrying
   *     the run's job ID and timestamp. While the job is running, the job store blocks the trigger
   *     ({@link DisallowConcurrentExecution}), and it fires right after the run.
   */
  private static TriggerBuilder<SimpleTrigger> newRunTrigger(JobKey jobKey) {
    return TriggerBuilder.newTrigger()
        .forJob(jobKey)
        .usingJobData(DATAKEY_TIMESTAMP, Instant.now().toEpochMilli())
        .usingJobData(DATAKEY_JOB_ID, UUID.randomUUID().toString())
        .startNow()
        .withSchedule(
            SimpleScheduleBuilder.simpleSchedule().withMisfireHandlingInstructionFireNow());
  }

  /**
   * @return the key of the trigger that starts a regular run of the provider. It exists while a
   *     regular run is running or waiting to start; the trigger of a retry run has a generated key.
   */
  static TriggerKey regularTriggerKey(String tenantId, String providerId) {
    return new TriggerKey(providerId, tenantId);
  }

  /**
   * Schedules a regular run of {@link HarvestProviderJob} for the provider.
   *
   * <ul>
   *   <li>If a regular run is already running or waiting to start, it is rejected.
   *   <li>If a retry run is in progress, the regular run's trigger is added to its job. The job
   *       store blocks it while the retry run is in progress, and it fires right after it. The
   *       retry run sees the waiting trigger and stops before its next download (see {@link
   *       HarvestProviderJob}).
   * </ul>
   *
   * <p>A waiting retry job is kept: the regular run deletes it when it starts (see {@link
   * #deleteRetryJob}). Until then, it can only fire into a busy provider and drops its items.
   *
   * @throws SchedulerException if a regular run for this provider is already scheduled, running or
   *     waiting to start, or the job can't be stored
   */
  public static void scheduleProviderJob(Scheduler scheduler, String tenantId, String providerId)
      throws SchedulerException {
    final var jobKey = new JobKey(providerId, tenantId);
    final var trigger =
        newRunTrigger(jobKey).withIdentity(regularTriggerKey(tenantId, providerId)).build();
    if (scheduler.checkExists(trigger.getKey())) {
      throw alreadyScheduled(providerId);
    }

    if (scheduler.checkExists(jobKey)) {
      try {
        scheduler.scheduleJob(trigger);
        LOGGER.info(
            "Tenant: {}, Provider: {}, a retry run is in progress, it is canceled and the regular"
                + " run starts after it",
            tenantId,
            providerId);
        return;
      } catch (ObjectAlreadyExistsException e) {
        throw alreadyScheduled(providerId);
      } catch (JobPersistenceException e) {
        if (scheduler.checkExists(jobKey)) {
          throw e;
        }
        // The retry run has ended meanwhile and its job is gone, so store a new job below
      }
    }

    scheduler.scheduleJob(createProviderJobDetail(jobKey), trigger);
  }

  /**
   * Schedules a retry run of {@link HarvestProviderJob} for the provider: it starts with the given
   * items, carried by its trigger, instead of the provider's fetch list.
   *
   * @throws SchedulerException if a job for this provider is already scheduled or running, or the
   *     job can't be stored
   */
  static void scheduleRetryRun(
      Scheduler scheduler, String tenantId, String providerId, FetchItemBatch initialItems)
      throws SchedulerException {
    final var jobKey = new JobKey(providerId, tenantId);
    if (scheduler.checkExists(jobKey)) {
      throw alreadyScheduled(providerId);
    }

    final var trigger =
        newRunTrigger(jobKey)
            .usingJobData(DATAKEY_RETRY_ITEMS, RetryItemsCodec.encode(initialItems.items()))
            .usingJobData(DATAKEY_RETRY_COUNT, initialItems.retryCount())
            .build();
    scheduler.scheduleJob(createProviderJobDetail(jobKey), trigger);
  }

  private static SchedulerException alreadyScheduled(String providerId) {
    return new ObjectAlreadyExistsException(
        "A job for provider with id '" + providerId + "' is already scheduled/running");
  }

  /**
   * Schedules a retry for the items a run has deferred: stores the one-shot {@link HarvestRetryJob}
   * {@code retry::<providerId>}, which fires when the deferred items are due (but not before {@link
   * #MIN_RETRY_DELAY}). When it fires, it starts a retry run of {@link HarvestProviderJob} with all
   * items, or drops them if the provider is busy at that time.
   */
  static void scheduleRetryJob(
      Scheduler scheduler, String tenantId, String providerId, FetchItemBatch deferredItems) {
    if (deferredItems.isEmpty()) {
      return;
    }

    try {
      final var jobKey = retryJobKey(tenantId, providerId);
      if (scheduler.checkExists(jobKey)) {
        LOGGER.warn(
            "Tenant: {}, Provider: {}, replacing an existing retry job", tenantId, providerId);
      }
      final var fireAt = retryAt(deferredItems.dueAt(), Instant.now());
      final var items = deferredItems.items();
      final var retryCount = deferredItems.retryCount();
      final var jobDetail =
          JobBuilder.newJob(HarvestRetryJob.class)
              .withIdentity(jobKey)
              .usingJobData(DATAKEY_TENANT, tenantId)
              .usingJobData(DATAKEY_PROVIDER_ID, providerId)
              .usingJobData(DATAKEY_RETRY_ITEMS, RetryItemsCodec.encode(items))
              .usingJobData(DATAKEY_RETRY_COUNT, retryCount)
              .build();
      final var trigger =
          TriggerBuilder.newTrigger()
              .withIdentity(jobKey.getName(), jobKey.getGroup())
              .forJob(jobKey)
              .startAt(Date.from(fireAt))
              .withSchedule(
                  SimpleScheduleBuilder.simpleSchedule().withMisfireHandlingInstructionFireNow())
              .build();
      scheduler.scheduleJob(jobDetail, Set.of(trigger), true);
      LOGGER.info(
          "Tenant: {}, Provider: {}, retry of {} item(s) scheduled at {}",
          tenantId,
          providerId,
          items.size(),
          fireAt);
    } catch (SchedulerException | RuntimeException e) {
      LOGGER.error(
          "Tenant: {}, Provider: {}, failed to schedule the retry of {} item(s)",
          tenantId,
          providerId,
          deferredItems.items().size(),
          e);
    }
  }

  /**
   * @param dueAt when the deferred items are due
   * @param now the current time
   * @return when the retry job fires: when the items are due, but not before {@link
   *     #MIN_RETRY_DELAY} from now
   */
  static Instant retryAt(Instant dueAt, Instant now) {
    final var earliest = now.plus(MIN_RETRY_DELAY);
    return dueAt.isAfter(earliest) ? dueAt : earliest;
  }

  /**
   * Deletes the provider's waiting retry job, because a regular run is starting: its fetch list
   * covers the retry job's items. A retry run of this provider stores its retry job before its run
   * is over, and Quartz starts the regular run only after that ({@link
   * DisallowConcurrentExecution}), so no retry job stored before the regular run is left behind.
   * Never throws, errors are logged.
   */
  static void deleteRetryJob(Scheduler scheduler, String tenantId, String providerId) {
    try {
      if (scheduler.deleteJob(retryJobKey(tenantId, providerId))) {
        LOGGER.info(
            "Tenant: {}, Provider: {}, deleted the waiting retry job, the regular run covers its"
                + " items",
            tenantId,
            providerId);
      }
    } catch (SchedulerException e) {
      LOGGER.warn(
          "Tenant: {}, Provider: {}, can't delete the waiting retry job: {}",
          tenantId,
          providerId,
          e.getMessage());
    }
  }

  /**
   * @return the key of the provider's retry job
   */
  static JobKey retryJobKey(String tenantId, String providerId) {
    return new JobKey(RETRY_KEY_PREFIX + providerId, tenantId);
  }

  /**
   * @return {@code true} if the job is a provider job with only a retry run, i.e. no regular run is
   *     running or waiting to start
   */
  static boolean isRetryRunOnly(Scheduler scheduler, JobKey jobKey) throws SchedulerException {
    return isProviderJob(scheduler.getJobDetail(jobKey))
        && !scheduler.checkExists(regularTriggerKey(jobKey.getGroup(), jobKey.getName()));
  }

  /**
   * Schedules a {@link HarvestTenantJob} that harvests all active providers of the tenant. Rejected
   * while a harvest of the tenant is in progress; retry jobs and retry runs don't count.
   *
   * @throws SchedulerException if a harvest for the tenant is already in progress, or the job can't
   *     be stored
   */
  public static void scheduleTenantJob(Scheduler scheduler, String tenantId)
      throws SchedulerException {
    if (isHarvestInProgress(scheduler, tenantId)) {
      throw new SchedulerException(
          "Harvesting for tenant '" + tenantId + "' is already in progress");
    } else {
      JobKey jobKey = new JobKey(TENANT_JOB_KEY, tenantId);
      JobDetail jobDetail = createJobDetail(HarvestTenantJob.class, jobKey);
      scheduler.scheduleJob(jobDetail, TriggerBuilder.newTrigger().startNow().build());
    }
  }

  /**
   * @return {@code true} if the tenant has a job other than its periodic job, its retry jobs and
   *     its retry runs
   */
  private static boolean isHarvestInProgress(Scheduler scheduler, String tenantId)
      throws SchedulerException {
    for (JobKey jobKey : scheduler.getJobKeys(jobGroupEquals(tenantId))) {
      if (!PERIODIC_JOB_KEY.equals(jobKey.getName())
          && !jobKey.getName().startsWith(RETRY_KEY_PREFIX)
          && !isRetryRunOnly(scheduler, jobKey)) {
        return true;
      }
    }
    return false;
  }

  public static Future<Void> createOrUpdateJobFromDbConfig(Context vertxContext, String tenantId) {
    return PeriodicConfigPgUtil.get(vertxContext, tenantId)
        .<Void>map(
            config -> {
              createOrUpdateJob(config, tenantId);
              return null;
            })
        .onFailure(
            cause ->
                LOGGER.error(
                    "Tenant: {}, failed scheduling job from PeriodicConfig: {}",
                    tenantId,
                    cause.getMessage()));
  }

  public static void createOrUpdateJob(PeriodicConfig config, String tenantId) {
    try {
      createOrUpdateJob(StdSchedulerFactory.getDefaultScheduler(), config, tenantId);
    } catch (SchedulerException e) {
      LOGGER.error("Tenant: {}, unable to get default scheduler: {}", tenantId, e.getMessage());
    }
  }

  public static void createOrUpdateJob(
      Scheduler scheduler, PeriodicConfig config, String tenantId) {
    if (config == null) {
      LOGGER.info("Tenant: {}, No PeriodicConfig present", tenantId);
      return;
    }
    JobKey jobKey = new JobKey(PERIODIC_JOB_KEY, tenantId);
    JobDetail jobDetail = createJobDetail(HarvestTenantPeriodicJob.class, jobKey);

    Trigger trigger = createTrigger(tenantId, config);
    if (trigger != null) {
      try {
        if (scheduler.checkExists(jobKey)) {
          scheduler.rescheduleJob(new TriggerKey(PERIODIC_JOB_KEY, tenantId), trigger);
          LOGGER.info(
              "Tenant: {}, Updated job trigger, next trigger: {}",
              tenantId,
              trigger.getNextFireTime());
        } else {
          scheduler.scheduleJob(jobDetail, trigger);
          LOGGER.info(
              "Tenant: {}, Scheduled new job, next trigger: {}",
              tenantId,
              trigger.getNextFireTime());
        }
      } catch (SchedulerException e) {
        LOGGER.error("Tenant: {}, Error scheduling job for tenant, {}", tenantId, e.getMessage());
      }
    } else {
      LOGGER.error("Tenant: {}, Error creating job trigger", tenantId);
    }
  }

  /**
   * Deletes the tenant's periodic job, e.g. when its periodic config is deleted. Pending retries
   * are kept. Never throws, errors are logged.
   */
  public static void deletePeriodicJob(String tenantId) {
    try {
      deletePeriodicJob(StdSchedulerFactory.getDefaultScheduler(), tenantId);
    } catch (SchedulerException e) {
      LOGGER.error("Tenant: {}, unable to get default scheduler: {}", tenantId, e.getMessage());
    }
  }

  /**
   * Deletes the tenant's periodic job, its tenant job, its retry jobs and its provider jobs, e.g.
   * when the tenant is disabled. A provider job is deleted with all its runs: pending ones
   * (triggers that haven't fired yet, for example a regular run waiting for a retry run) and the
   * one in progress. A provider run in progress sees that its job is gone: it stops before its next
   * download and schedules no retry (see {@link HarvestProviderJob}). A tenant run in progress
   * isn't stopped and may still schedule provider jobs. Never throws, errors are logged.
   *
   * @return the job IDs of the pending tenant and provider runs that were removed: their job infos
   *     were written when they were scheduled, and stay behind unless the caller deletes them. The
   *     job info of a run in progress is kept, the run records its result when it ends.
   */
  public static List<String> deleteAllJobs(String tenantId) {
    try {
      return deleteAllJobs(StdSchedulerFactory.getDefaultScheduler(), tenantId);
    } catch (SchedulerException e) {
      LOGGER.error("Tenant: {}, unable to get default scheduler: {}", tenantId, e.getMessage());
      return List.of();
    }
  }

  /**
   * @see #deleteAllJobs(String)
   */
  static List<String> deleteAllJobs(Scheduler scheduler, String tenantId) {
    deletePeriodicJob(scheduler, tenantId);
    final List<String> removedJobIds = new ArrayList<>();
    try {
      final List<JobKey> jobKeys = new ArrayList<>();
      for (JobKey jobKey : scheduler.getJobKeys(jobGroupEquals(tenantId))) {
        final var jobType = determineJobType(scheduler, jobKey);
        switch (jobType) {
          case RETRY_JOB -> jobKeys.add(jobKey);
          case TENANT_JOB, PROVIDER_JOB -> {
            final var jobDetail = scheduler.getJobDetail(jobKey);
            pendingTriggers(scheduler, jobKey).stream()
                .map(trigger -> runJobId(jobDetail, trigger))
                .filter(Objects::nonNull)
                .forEach(removedJobIds::add);
            jobKeys.add(jobKey);
          }
        }
      }
      if (!jobKeys.isEmpty()) {
        scheduler.deleteJobs(jobKeys);
      }
      LOGGER.info(
          "Tenant: {}, deleted {} tenant, retry and provider job(s), {} of their runs had not"
              + " started",
          tenantId,
          jobKeys.size(),
          removedJobIds.size());
    } catch (SchedulerException e) {
      LOGGER.error(
          "Tenant: {}, error deleting tenant, retry and provider jobs: {}",
          tenantId,
          e.getMessage());
    }
    return removedJobIds;
  }

  private enum JobType {
    RETRY_JOB,
    TENANT_JOB,
    PROVIDER_JOB,
    UNKNOWN
  }

  private static JobType determineJobType(final Scheduler scheduler, final JobKey jobKey)
      throws SchedulerException {
    if (jobKey.getName().startsWith(RETRY_KEY_PREFIX)) {
      return JobType.RETRY_JOB;
    }
    if (TENANT_JOB_KEY.equals(jobKey.getName())) {
      return JobType.TENANT_JOB;
    }
    if (isProviderJob(scheduler.getJobDetail(jobKey))) {
      return JobType.PROVIDER_JOB;
    }
    return JobType.UNKNOWN;
  }

  /**
   * @return the job ID of the run the trigger starts: a provider run has it in its trigger, the
   *     tenant job in its job detail (as in {@link JobInfoUtil#createJobInfo})
   */
  private static String runJobId(JobDetail jobDetail, Trigger trigger) {
    final var triggerJobId = trigger.getJobDataMap().getString(DATAKEY_JOB_ID);
    return triggerJobId != null
        ? triggerJobId
        : jobDetail.getJobDataMap().getString(DATAKEY_JOB_ID);
  }

  private static boolean isProviderJob(JobDetail jobDetail) {
    return jobDetail != null && HarvestProviderJob.class.equals(jobDetail.getJobClass());
  }

  /**
   * @return the job's triggers that haven't fired yet. The trigger of a run in progress has fired:
   *     it stays stored until the run is over.
   */
  private static List<Trigger> pendingTriggers(Scheduler scheduler, JobKey jobKey)
      throws SchedulerException {
    return scheduler.getTriggersOfJob(jobKey).stream()
        .filter(trigger -> trigger.getPreviousFireTime() == null)
        .map(Trigger.class::cast)
        .toList();
  }

  /**
   * @see #deletePeriodicJob(String)
   */
  private static void deletePeriodicJob(Scheduler scheduler, String tenantId) {
    JobKey jobKey = new JobKey(PERIODIC_JOB_KEY, tenantId);
    try {
      if (scheduler.checkExists(jobKey)) {
        scheduler.deleteJob(jobKey);
        LOGGER.info("Tenant: {}, removed job from schedule", tenantId);
      } else LOGGER.warn("Tenant: {}, no scheduled job found", tenantId);
    } catch (SchedulerException e) {
      LOGGER.error("Tenant: {}, error deleting job: {}", tenantId, e.getMessage());
    }
  }

  private static Trigger createTrigger(String tenantId, PeriodicConfig config) {
    LocalDateTime start =
        config.getStartAt().toInstant().atZone(ZoneId.systemDefault()).toLocalDateTime();
    CronScheduleBuilder cronScheduleBuilder;
    switch (config.getPeriodicInterval()) {
      case DAILY:
        cronScheduleBuilder =
            CronScheduleBuilder.dailyAtHourAndMinute(start.getHour(), start.getMinute());
        break;
      case WEEKLY:
        cronScheduleBuilder =
            CronScheduleBuilder.cronSchedule(
                String.format(
                    "0 %d %d ? * %s",
                    start.getMinute(),
                    start.getHour(),
                    start.getDayOfWeek().toString().substring(0, 3)));
        break;
      case MONTHLY:
        if (start.getDayOfMonth() > 28) {
          cronScheduleBuilder =
              CronScheduleBuilder.cronSchedule(
                  String.format("0 %d %d L * ?", start.getMinute(), start.getHour()));
        } else {
          cronScheduleBuilder =
              CronScheduleBuilder.monthlyOnDayAndHourAndMinute(
                  start.getDayOfMonth(), start.getHour(), start.getMinute());
        }
        break;
      default:
        return null;
    }

    Date startAt =
        (config.getLastTriggeredAt() != null
                && config.getLastTriggeredAt().compareTo(config.getStartAt()) >= 0)
            ? DateBuilder.nextGivenSecondDate(config.getLastTriggeredAt(), 1)
            : config.getStartAt();

    return TriggerBuilder.newTrigger()
        .startAt(startAt)
        .withIdentity(new TriggerKey(PERIODIC_JOB_KEY, tenantId))
        .withSchedule(cronScheduleBuilder.withMisfireHandlingInstructionFireAndProceed())
        .build();
  }

  private SchedulingUtil() {}
}
