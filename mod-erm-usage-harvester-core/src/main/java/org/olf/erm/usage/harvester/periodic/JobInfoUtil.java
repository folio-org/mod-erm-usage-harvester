package org.olf.erm.usage.harvester.periodic;

import static org.folio.rest.impl.ErmUsageHarvesterAPI.TABLE_NAME_JOBS;
import static org.folio.rest.jaxrs.model.JobInfo.Type.PERIODIC;
import static org.folio.rest.jaxrs.model.JobInfo.Type.PROVIDER;
import static org.folio.rest.jaxrs.model.JobInfo.Type.TENANT;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_JOB_ID;
import static org.olf.erm.usage.harvester.periodic.AbstractHarvestJob.DATAKEY_TIMESTAMP;
import static org.olf.erm.usage.harvester.periodic.SchedulingUtil.PERIODIC_JOB_KEY;
import static org.olf.erm.usage.harvester.periodic.SchedulingUtil.TENANT_JOB_KEY;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import java.util.List;
import org.folio.rest.jaxrs.model.JobInfo;
import org.folio.rest.persist.Criteria.Criteria;
import org.folio.rest.persist.Criteria.Criterion;
import org.folio.rest.persist.PostgresClient;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.Trigger;

public final class JobInfoUtil {

  private JobInfoUtil() {}

  /**
   * A {@link HarvestRetryJob} only starts a provider run, which gets its own job info. So it has no
   * job info of its own, neither when it is scheduled nor when it runs (and it carries no
   * timestamp). Without this check, it would be recorded as a provider job with the provider ID
   * {@code retry::<providerId>}.
   *
   * @return {@code false} if the job gets no job info of its own
   */
  static boolean hasOwnJobInfo(JobDetail jobDetail) {
    return !HarvestRetryJob.class.equals(jobDetail.getJobClass());
  }

  /**
   * @param jobDetail the job detail properties of the given job instance
   * @param trigger the trigger that starts the run
   * @return the job info of the run
   */
  static JobInfo createJobInfo(JobDetail jobDetail, Trigger trigger) {
    // A new map each time, since the periodic job's data is changed in place before a run
    final var data = new JobDataMap(jobDetail.getJobDataMap());
    data.putAll(trigger.getJobDataMap());
    JobInfo jobInfo = new JobInfo();
    JobKey jobKey = jobDetail.getKey();
    if (List.of(PERIODIC_JOB_KEY, TENANT_JOB_KEY).contains(jobKey.getName())) {
      jobInfo.setType(PERIODIC_JOB_KEY.equals(jobKey.getName()) ? PERIODIC : TENANT);
    } else {
      jobInfo.setType(PROVIDER);
      jobInfo.setProviderId(jobKey.getName());
    }
    jobInfo.setId(data.getString(DATAKEY_JOB_ID));
    jobInfo.setTimestamp(data.getLong(DATAKEY_TIMESTAMP));
    return jobInfo;
  }

  public static Future<String> upsertJobInfo(Vertx vertx, JobInfo jobInfo, String tenantId) {
    return PostgresClient.getInstance(vertx, tenantId)
        .upsert(TABLE_NAME_JOBS, jobInfo.getId(), jobInfo);
  }

  /**
   * Deletes the job infos with the given IDs, e.g. those of runs removed before they started.
   *
   * @return a future that fails if any of them can't be deleted
   */
  public static Future<Void> deleteJobInfos(Vertx vertx, String tenantId, List<String> jobIds) {
    final var postgresClient = PostgresClient.getInstance(vertx, tenantId);
    return Future.all(
            jobIds.stream().map(id -> postgresClient.delete(TABLE_NAME_JOBS, id)).toList())
        .mapEmpty();
  }

  static Future<RowSet<Row>> deletePeriodicJobInfo(Vertx vertx, String tenantId) {
    Criterion deleteCriterion =
        new Criterion()
            .addCriterion(
                new Criteria().addField("'type'").setOperation("=").setVal(PERIODIC.value()))
            .addCriterion(new Criteria().addField("'nextStart'").setOperation("!=").setVal("null"));
    return PostgresClient.getInstance(vertx, tenantId).delete(TABLE_NAME_JOBS, deleteCriterion);
  }
}
