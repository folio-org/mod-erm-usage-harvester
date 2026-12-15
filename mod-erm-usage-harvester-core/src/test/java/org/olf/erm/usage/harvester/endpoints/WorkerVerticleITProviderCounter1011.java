package org.olf.erm.usage.harvester.endpoints;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.folio.rest.jaxrs.model.CounterReport;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.olf.erm.usage.harvester.FetchItem;

/**
 * Every fetch fails with COUNTER exception 1011 (Report Queued for Processing). The endpoint has no
 * error handling strategy of its own, so the module's default strategy handles the failure.
 */
public class WorkerVerticleITProviderCounter1011 implements ServiceEndpointProvider {

  public static final String SERVICE_TYPE = "wvitpcounter1011";
  public static final AtomicInteger CLOSED = new AtomicInteger();
  public static final List<FetchItem> FETCHED = new CopyOnWriteArrayList<>();

  public static void reset() {
    CLOSED.set(0);
    FETCHED.clear();
  }

  @Override
  public String getServiceType() {
    return SERVICE_TYPE;
  }

  @Override
  public String getServiceName() {
    return "WorkerVerticleITProviderCounter1011";
  }

  @Override
  public String getServiceDescription() {
    return "Test Provider answering every fetch with COUNTER exception 1011";
  }

  @Override
  public ServiceEndpoint create(Vertx vertx, UsageDataProvider provider) {
    return new ServiceEndpoint() {
      @Override
      public Future<List<CounterReport>> fetchReport(
          String report, String beginDate, String endDate) {
        FETCHED.add(new FetchItem(report, beginDate, endDate));
        return Future.failedFuture(
            CounterApiException.fromReportHeader(
                    "[{\"Code\":1011,\"Message\":\"Report Queued for Processing\"}]")
                .orElseThrow());
      }

      @Override
      public void close() {
        CLOSED.incrementAndGet();
      }
    };
  }
}
