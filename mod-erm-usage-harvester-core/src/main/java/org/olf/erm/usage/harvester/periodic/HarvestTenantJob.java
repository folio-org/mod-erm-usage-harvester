package org.olf.erm.usage.harvester.periodic;

import static org.olf.erm.usage.harvester.periodic.AwaitFailuresUtil.jobFailure;

import io.vertx.core.Context;
import io.vertx.core.Future;
import java.util.List;
import java.util.Objects;
import org.folio.rest.jaxrs.model.UsageDataProviders;
import org.olf.erm.usage.harvester.WebClientProvider;
import org.olf.erm.usage.harvester.client.ExtUsageDataProvidersClientImpl;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.SchedulerException;

public class HarvestTenantJob extends AbstractHarvestJob {

  @Override
  public void execute(JobExecutionContext context) throws JobExecutionException {
    Context vertxContext;
    try {
      vertxContext = (Context) context.getScheduler().getContext().get("vertxContext");
    } catch (SchedulerException e) {
      throw new JobExecutionException(e);
    }

    final Future<List<String>> unscheduledProviderIds =
        new ExtUsageDataProvidersClientImpl(
                vertxContext.config().getString("okapiUrl"),
                getTenantId(),
                WebClientProvider.get(vertxContext.owner()))
            .getActiveProviders()
            .map(UsageDataProviders::getUsageDataProviders)
            .map(
                udps ->
                    udps.stream()
                        .map(
                            udp -> {
                              try {
                                SchedulingUtil.scheduleProviderJob(
                                    context.getScheduler(), getTenantId(), udp.getId());
                              } catch (SchedulerException e) {
                                return udp.getId();
                              }
                              return null;
                            })
                        .filter(Objects::nonNull)
                        .toList());
    try {
      context.setResult(unscheduledProviderIds.await());
    } catch (Exception e) {
      // await() rethrows the cause as is, checked ones and InterruptedException included
      throw jobFailure(e);
    }
  }
}
