package org.olf.erm.usage.harvester.endpoints;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.folio.rest.jaxrs.model.CounterReport;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.RetryLater;

/**
 * Records every fetch and returns no reports. A fetch starting in {@link #GATED_YEAR} only
 * completes once {@link #GATE} is completed, so a test decides how long a run that fetches it
 * lasts. With {@link #DEFER_GATED} set, such a fetch then fails, and the error handling strategy
 * answers with {@link RetryLater}, so the item ends up deferred.
 */
public class WorkerVerticleITProviderGated implements ServiceEndpointProvider {

  public static final String SERVICE_TYPE = "wvitpgated";
  public static final String GATED_YEAR = "2017";
  public static final List<FetchItem> FETCHED = new CopyOnWriteArrayList<>();
  public static volatile CompletableFuture<Void> GATE = new CompletableFuture<>();
  public static volatile boolean DEFER_GATED = false;

  public static void reset() {
    FETCHED.clear();
    DEFER_GATED = false;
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
          return Future.fromCompletionStage(GATE)
              .compose(
                  v ->
                      DEFER_GATED
                          ? Future.failedFuture(new IllegalStateException("Report not ready yet"))
                          : Future.succeededFuture(List.of()));
        }
        return Future.succeededFuture(List.of());
      }

      @Override
      public Optional<ErrorHandlingStrategy> getErrorHandlingStrategy(
          UsageDataProvider usageDataProvider) {
        if (!DEFER_GATED) {
          return Optional.empty();
        }
        return Optional.of(
            (item, retryCount, t) ->
                new RetryLater(List.of(item), retryCount + 1, Duration.ofMinutes(30), "Not ready"));
      }

      @Override
      public void close() {
        // nothing to release
      }
    };
  }
}
