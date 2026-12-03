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
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.folio.rest.jaxrs.model.PeriodicConfig;
import org.olf.erm.usage.harvester.worker.FetchItemBatch;
import org.quartz.CronScheduleBuilder;
import org.quartz.DateBuilder;
import org.quartz.Job;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.SimpleScheduleBuilder;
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

  private static JobDetail createJobDetail(
      Class<? extends Job> jobClass, JobKey jobKey, String providerId) {
    return JobBuilder.newJob(jobClass)
        .withIdentity(jobKey)
        .usingJobData(DATAKEY_TENANT, jobKey.getGroup())
        .usingJobData(DATAKEY_PROVIDER_ID, providerId)
        .usingJobData(DATAKEY_TIMESTAMP, Instant.now().toEpochMilli())
        .usingJobData(DATAKEY_JOB_ID, UUID.randomUUID().toString())
        .build();
  }

  /**
   * Schedules a regular run of {@link HarvestProviderJob} for the provider.
   *
   * <ul>
   *   <li>If a regular run is already running or waiting to start, it is rejected.
   *   <li>If a retry run is in progress, the regular run starts once it is over (see {@link
   *       HarvestDeferredStartJob}).
   *   <li>A waiting retry job is kept.
   * </ul>
   *
   * @throws SchedulerException if a regular run for this provider is already scheduled, running or
   *     waiting to start, or the job can't be stored
   */
  public static void scheduleProviderJob(Scheduler scheduler, String tenantId, String providerId)
      throws SchedulerException {
    final var jobKey = new JobKey(providerId, tenantId);
    if (scheduler.checkExists(HarvestDeferredStartJob.startJobKey(tenantId, providerId))) {
      throw alreadyScheduled(providerId);
    }

    if (isRetryRun(scheduler.getJobDetail(jobKey))) {
      HarvestDeferredStartJob.schedule(scheduler, tenantId, providerId);
      return;
    }

    if (scheduler.checkExists(jobKey)) {
      throw alreadyScheduled(providerId);
    }

    final var jobDetail = createJobDetail(HarvestProviderJob.class, jobKey, providerId);
    scheduler.scheduleJob(jobDetail, TriggerBuilder.newTrigger().startNow().build());
  }

  /**
   * Schedules a retry run of {@link HarvestProviderJob} for the provider: it starts with the given
   * items instead of the provider's fetch list.
   *
   * @throws SchedulerException if a job for this provider is already scheduled or running, or the
   *     job can't be stored
   */
  static void scheduleProviderJob(
      Scheduler scheduler, String tenantId, String providerId, FetchItemBatch initialItems)
      throws SchedulerException {
    final var jobKey = new JobKey(providerId, tenantId);
    if (scheduler.checkExists(jobKey)) {
      throw alreadyScheduled(providerId);
    }

    final var jobDetail = createJobDetail(HarvestProviderJob.class, jobKey, providerId);
    jobDetail
        .getJobDataMap()
        .put(DATAKEY_RETRY_ITEMS, RetryItemsCodec.encode(initialItems.items()));
    jobDetail.getJobDataMap().put(DATAKEY_RETRY_COUNT, initialItems.retryCount());
    scheduler.scheduleJob(jobDetail, TriggerBuilder.newTrigger().startNow().build());
  }

  private static SchedulerException alreadyScheduled(String providerId) {
    return new SchedulerException(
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
   * @return the key of the provider's retry job
   */
  static JobKey retryJobKey(String tenantId, String providerId) {
    return new JobKey(RETRY_KEY_PREFIX + providerId, tenantId);
  }

  /**
   * @return {@code true} if the job is a provider job of a retry run, i.e. it carries retry items
   */
  static boolean isRetryRun(JobDetail jobDetail) {
    return jobDetail != null
        && HarvestProviderJob.class.equals(jobDetail.getJobClass())
        && jobDetail.getJobDataMap().containsKey(DATAKEY_RETRY_ITEMS);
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
      JobDetail jobDetail = createJobDetail(HarvestTenantJob.class, jobKey, null);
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
          && !isRetryRun(scheduler.getJobDetail(jobKey))) {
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
    JobDetail jobDetail = createJobDetail(HarvestTenantPeriodicJob.class, jobKey, null);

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
   * and deferred starts are kept. Never throws, errors are logged.
   */
  public static void deletePeriodicJob(String tenantId) {
    try {
      deletePeriodicJob(StdSchedulerFactory.getDefaultScheduler(), tenantId);
    } catch (SchedulerException e) {
      LOGGER.error("Tenant: {}, unable to get default scheduler: {}", tenantId, e.getMessage());
    }
  }

  /**
   * Deletes the tenant's periodic job, its retry jobs and its deferred starts, e.g. when the tenant
   * is disabled. Runs in progress aren't stopped. Never throws, errors are logged.
   */
  public static void deleteAllJobs(String tenantId) {
    try {
      deleteAllJobs(StdSchedulerFactory.getDefaultScheduler(), tenantId);
    } catch (SchedulerException e) {
      LOGGER.error("Tenant: {}, unable to get default scheduler: {}", tenantId, e.getMessage());
    }
  }

  /**
   * @see #deleteAllJobs(String)
   */
  static void deleteAllJobs(Scheduler scheduler, String tenantId) {
    deletePeriodicJob(scheduler, tenantId);
    try {
      final List<JobKey> keys =
          scheduler.getJobKeys(jobGroupEquals(tenantId)).stream()
              .filter(
                  jobKey ->
                      jobKey.getName().startsWith(RETRY_KEY_PREFIX)
                          || jobKey.getName().startsWith(HarvestDeferredStartJob.START_KEY_PREFIX))
              .toList();
      if (!keys.isEmpty()) {
        scheduler.deleteJobs(keys);
        LOGGER.info(
            "Tenant: {}, deleted {} retry job(s) and deferred start(s)", tenantId, keys.size());
      }
    } catch (SchedulerException e) {
      LOGGER.error(
          "Tenant: {}, error deleting retry jobs and deferred starts: {}",
          tenantId,
          e.getMessage());
    }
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
