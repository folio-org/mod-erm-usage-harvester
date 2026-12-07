package org.olf.erm.usage.harvester.endpoints;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.folio.rest.jaxrs.model.CounterReport;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.olf.erm.usage.harvester.FetchItem;

/**
 * Records every fetch and returns no reports. A fetch starting in {@link #GATED_YEAR} only
 * completes once {@link #GATE} is completed, so a test decides how long a run that fetches it
 * lasts.
 */
public class WorkerVerticleITProviderGated implements ServiceEndpointProvider {

  public static final String SERVICE_TYPE = "wvitpgated";
  public static final String GATED_YEAR = "2017";
  public static final List<FetchItem> FETCHED = new CopyOnWriteArrayList<>();
  public static volatile CompletableFuture<Void> GATE = new CompletableFuture<>();

  public static void reset() {
    FETCHED.clear();
    GATE.complete(null);
    GATE = new CompletableFuture<>();
  }

  @Override
  public String getServiceType() {
    return SERVICE_TYPE;
  }

  @Override
  public String getServiceName() {
    return "WorkerVerticleITProviderGated";
  }

  @Override
  public String getServiceDescription() {
    return "Test Provider holding back one fetch until the test releases it";
  }

  @Override
  public ServiceEndpoint create(Vertx vertx, UsageDataProvider provider) {
    return new ServiceEndpoint() {
      @Override
      public Future<List<CounterReport>> fetchReport(
          String report, String beginDate, String endDate) {
        FETCHED.add(new FetchItem(report, beginDate, endDate));
        if (beginDate.startsWith(GATED_YEAR + "-")) {
          return Future.fromCompletionStage(GATE).map(v -> List.of());
        }
        return Future.succeededFuture(List.of());
      }

      @Override
      public void close() {
        // nothing to release
      }
    };
  }
}
