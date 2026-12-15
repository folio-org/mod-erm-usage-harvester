package org.olf.erm.usage.harvester.endpoints;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.folio.rest.jaxrs.model.CounterReport;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.RetryLater;

/**
 * Records every fetch and returns no reports. The first fetch of an item starting in {@link
 * #DEFERRED_YEAR} fails, and the error handling strategy answers with {@link RetryLater} after
 * {@link #DELAY}, so the item ends up deferred. Any later fetch of it succeeds, so the retry run
 * harvests it.
 */
public class WorkerVerticleITProviderRetryOnce implements ServiceEndpointProvider {

  public static final String SERVICE_TYPE = "wvitpretryonce";
  public static final String DEFERRED_YEAR = "2019";
  public static final Duration DELAY = Duration.ofSeconds(1);
  public static final List<FetchItem> FETCHED = new CopyOnWriteArrayList<>();
  private static final Set<FetchItem> FAILED_ONCE = ConcurrentHashMap.newKeySet();

  public static void reset() {
    FETCHED.clear();
    FAILED_ONCE.clear();
  }

  @Override
  public String getServiceType() {
    return SERVICE_TYPE;
  }

  @Override
  public String getServiceName() {
    return "WorkerVerticleITProviderRetryOnce";
  }

  @Override
  public String getServiceDescription() {
    return "Test Provider deferring some items once";
  }

  @Override
  public ServiceEndpoint create(Vertx vertx, UsageDataProvider provider) {
    return new ServiceEndpoint() {
      @Override
      public Future<List<CounterReport>> fetchReport(
          String report, String beginDate, String endDate) {
        final var item = new FetchItem(report, beginDate, endDate);
        FETCHED.add(item);
        if (beginDate.startsWith(DEFERRED_YEAR + "-") && FAILED_ONCE.add(item)) {
          return Future.failedFuture(new IllegalStateException("Report not ready yet"));
        }
        return Future.succeededFuture(List.of());
      }

      @Override
      public Optional<ErrorHandlingStrategy> getErrorHandlingStrategy(
          UsageDataProvider usageDataProvider) {
        return Optional.of(
            (item, retryCount, t) ->
                new RetryLater(List.of(item), retryCount + 1, DELAY, "Not ready"));
      }

      @Override
      public void close() {
        // nothing to release
      }
    };
  }
}
