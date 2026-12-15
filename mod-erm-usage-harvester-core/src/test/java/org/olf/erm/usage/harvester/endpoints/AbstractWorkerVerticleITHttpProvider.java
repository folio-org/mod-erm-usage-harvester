package org.olf.erm.usage.harvester.endpoints;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.ext.web.client.WebClient;
import java.util.List;
import org.folio.rest.jaxrs.model.CounterReport;
import org.folio.rest.jaxrs.model.Report;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.olf.erm.usage.harvester.DateUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fetches each report from the provider's service URL (a WireMock stub in the tests), with the
 * report and its dates as query parameters, and returns one report per month of the fetched range.
 * Subclasses can delay each fetch, without blocking a thread, and make a fetch fail once the
 * response is there.
 */
abstract class AbstractWorkerVerticleITHttpProvider implements ServiceEndpointProvider {

  /** Decides, once the response is there, whether a fetch fails: it fails if this throws. */
  @FunctionalInterface
  protected interface FetchCheck {
    void check(String beginDate, String endDate);
  }

  private final String serviceType;
  private final String serviceDescription;
  private final long fetchDelayMillis;

  protected AbstractWorkerVerticleITHttpProvider(
      final String serviceType, final String serviceDescription, final long fetchDelayMillis) {
    this.serviceType = serviceType;
    this.serviceDescription = serviceDescription;
    this.fetchDelayMillis = fetchDelayMillis;
  }

  /**
   * @return the check for the fetches of one endpoint; it may keep state for that endpoint. Lets
   *     every fetch succeed by default.
   */
  protected FetchCheck newFetchCheck() {
    return (beginDate, endDate) -> {};
  }

  @Override
  public String getServiceType() {
    return serviceType;
  }

  @Override
  public String getServiceName() {
    return getClass().getSimpleName();
  }

  @Override
  public String getServiceDescription() {
    return serviceDescription;
  }

  @Override
  public ServiceEndpoint create(Vertx vertx, UsageDataProvider provider) {
    final WebClient client = WebClient.create(vertx);
    final FetchCheck fetchCheck = newFetchCheck();
    final Logger log = LoggerFactory.getLogger(getClass());
    final String serviceUrl = provider.getHarvestingConfig().getSushiConfig().getServiceUrl();

    return new ServiceEndpoint() {
      @Override
      public Future<List<CounterReport>> fetchReport(
          String report, String beginDate, String endDate) {
        log.info("Fetching report {} {} {}", report, beginDate, endDate);
        final Future<?> delay =
            fetchDelayMillis > 0 ? vertx.timer(fetchDelayMillis) : Future.succeededFuture();
        return delay
            .compose(
                v ->
                    client
                        .getAbs(serviceUrl.concat("/"))
                        .addQueryParam("report", report)
                        .addQueryParam("begin", beginDate)
                        .addQueryParam("end", endDate)
                        .send())
            .map(
                resp -> {
                  fetchCheck.check(beginDate, endDate);
                  return DateUtil.getYearMonths(beginDate, endDate).stream()
                      .map(
                          ym ->
                              new CounterReport()
                                  .withReportName(report)
                                  .withReport(
                                      new Report().withAdditionalProperty("month", ym.toString()))
                                  .withRelease("4")
                                  .withProviderId("providerId")
                                  .withYearMonth(ym.toString()))
                      .toList();
                });
      }

      @Override
      public void close() {
        client.close();
      }
    };
  }
}
