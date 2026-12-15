package org.olf.erm.usage.harvester.endpoints;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.folio.rest.jaxrs.model.CounterReport;
import org.folio.rest.jaxrs.model.Report;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.RetryLater;

/**
 * Every fetch fails, and the error handling strategy answers every failure with {@link RetryLater}
 * for the failed item, so these items end up deferred. Only a fetch starting at {@link
 * #UPLOAD_BEGIN} succeeds and returns {@link #REPORTS_PER_FETCH} reports, enough failed uploads to
 * abort the run.
 */
public class WorkerVerticleITProviderRetryLater implements ServiceEndpointProvider {

  public static final String SERVICE_TYPE = "wvitpretrylater";
  public static final Duration DELAY = Duration.ofMinutes(30);
  public static final String REASON = "Report Queued for Processing";
  public static final String UPLOAD_BEGIN = "2025-03-01";
  public static final int REPORTS_PER_FETCH = 5;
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
    return "WorkerVerticleITProviderRetryLater";
  }

  @Override
  public String getServiceDescription() {
    return "Test Provider deferring every item";
  }

  @Override
  public ServiceEndpoint create(Vertx vertx, UsageDataProvider provider) {
    return new ServiceEndpoint() {
      @Override
      public Future<List<CounterReport>> fetchReport(
          String report, String beginDate, String endDate) {
        FETCHED.add(new FetchItem(report, beginDate, endDate));
        if (UPLOAD_BEGIN.equals(beginDate)) {
          return Future.succeededFuture(
              IntStream.range(0, REPORTS_PER_FETCH)
                  .mapToObj(
                      i ->
                          new CounterReport()
                              .withReportName(report)
                              .withYearMonth(beginDate.substring(0, 7))
                              .withReport(new Report()))
                  .toList());
        }
        return Future.failedFuture(new IllegalStateException("Report not ready yet"));
      }

      @Override
      public Optional<ErrorHandlingStrategy> getErrorHandlingStrategy(UsageDataProvider provider) {
        return Optional.of(
            (item, retryCount, t) -> new RetryLater(List.of(item), retryCount + 1, DELAY, REASON));
      }

      @Override
      public void close() {
        CLOSED.incrementAndGet();
      }
    };
  }
}
