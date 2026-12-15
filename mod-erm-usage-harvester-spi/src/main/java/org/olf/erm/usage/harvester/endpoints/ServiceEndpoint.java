package org.olf.erm.usage.harvester.endpoints;

import com.google.common.base.Strings;
import com.google.common.collect.Lists;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.Json;
import io.vertx.core.net.ProxyOptions;
import io.vertx.core.net.ProxyType;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.UUID;
import org.folio.rest.jaxrs.model.CounterReport;
import org.folio.rest.jaxrs.model.HarvestingConfig;
import org.folio.rest.jaxrs.model.Report;
import org.folio.rest.jaxrs.model.SushiConfig;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public interface ServiceEndpoint extends AutoCloseable {

  Logger LOG = LoggerFactory.getLogger(ServiceEndpoint.class);

  /**
   * Fetches a report from a provider and returns a list containing a {@link CounterReport} for each
   * month in the requested range.
   *
   * <p>Use {@link ServiceEndpoint#createCounterReport(String, String, UsageDataProvider,
   * YearMonth)} for creating a {@link CounterReport}
   *
   * @param report requested report type
   * @param beginDate start date (e.g. "2018-01-01")
   * @param endDate end date (e.g. "2018-12-31")
   * @return Future with a List of {@link CounterReport}
   * @throws CounterApiException if the provider returned COUNTER exceptions, either in the report
   *     header or as the whole response body; carries the codes for the {@link
   *     ErrorHandlingStrategy}
   * @throws InvalidReportException if the fetched report is invalid or can't be parsed
   * @throws ServiceEndpointException if the provider responded with an HTTP error status
   * @throws TooManyRequestsException if the provider responded with HTTP 429 without COUNTER
   *     exceptions
   * @throws UnsupportedReportTypeException if the requested report type is not supported
   */
  Future<List<CounterReport>> fetchReport(String report, String beginDate, String endDate);

  /**
   * Releases the resources this endpoint owns (e.g. HTTP clients). Unlike {@link
   * AutoCloseable#close()}, it throws no checked exception.
   */
  @Override
  void close();

  /**
   * Checks that a service URL is a valid absolute http(s) URL with a host and, if it has a port, a
   * port between 1 and 65535.
   *
   * @param serviceUrl the service URL to check
   * @throws InvalidServiceURLException if the service URL is invalid. It has no cause on purpose:
   *     the job info shows the message of the root cause.
   */
  static void requireValidServiceUrl(String serviceUrl) {
    URL url;
    try {
      url = new URI(serviceUrl).toURL();
    } catch (MalformedURLException | URISyntaxException | IllegalArgumentException e) {
      throw new InvalidServiceURLException(serviceUrl);
    }
    // not URI.getHost() and URI.getPort(): they don't support host names with an underscore
    boolean isHttp = Set.of("http", "https").contains(url.getProtocol());
    boolean isValidPort = url.getPort() == -1 || (url.getPort() >= 1 && url.getPort() <= 65535);
    if (!isHttp || url.getHost().isEmpty() || !isValidPort) {
      throw new InvalidServiceURLException(serviceUrl);
    }
  }

  static CounterReport createCounterReport(
      String reportData, String reportName, UsageDataProvider provider, YearMonth yearMonth) {
    CounterReport cr = new CounterReport();
    cr.setId(UUID.randomUUID().toString());
    cr.setYearMonth(yearMonth.toString());
    cr.setReportName(reportName);
    cr.setRelease(provider.getHarvestingConfig().getReportRelease());
    cr.setProviderId(provider.getId());
    cr.setDownloadTime(Date.from(Instant.now()));
    if (reportData != null) {
      cr.setReport(Json.decodeValue(reportData, Report.class));
    } else {
      cr.setFailedAttempts(1);
    }
    return cr;
  }

  static Throwable createErrorResponseException(int statusCode, String statusMessage, String body) {
    return CounterApiException.fromBareBody(statusCode, statusMessage, body)
        .<Throwable>map(e -> e)
        .orElseGet(
            () ->
                statusCode == 429
                    ? new TooManyRequestsException()
                    : new ServiceEndpointException(statusCode, statusMessage, body));
  }

  static RuntimeException createReportHeaderException(String exceptionsJson) {
    return CounterApiException.fromReportHeader(exceptionsJson)
        .<RuntimeException>map(e -> e)
        .orElseGet(() -> new InvalidReportException(exceptionsJson));
  }

  static List<ServiceEndpointProvider> getAvailableProviders() {
    ServiceLoader<ServiceEndpointProvider> loader =
        ServiceLoader.load(ServiceEndpointProvider.class);
    return Lists.newArrayList(loader.iterator());
  }

  /**
   * Creates the service endpoint for a usage data provider, using the {@link
   * ServiceEndpointProvider} (found via {@link ServiceLoader}) whose service type matches the
   * provider's {@code harvestingConfig.sushiConfig.serviceType}.
   *
   * @param vertx the Vert.x instance the endpoint runs on
   * @param provider the usage data provider to harvest
   * @return the service endpoint, or {@code null} if the provider has no service type or no
   *     implementation for its service type is available
   * @throws InvalidServiceURLException if the implementation rejects the service URL
   * @throws NullPointerException if {@code vertx} or {@code provider} is {@code null}, or if a
   *     setting required by the implementation is missing
   */
  static ServiceEndpoint create(Vertx vertx, UsageDataProvider provider) {
    Objects.requireNonNull(vertx);
    Objects.requireNonNull(provider);

    String serviceType =
        Optional.ofNullable(provider.getHarvestingConfig())
            .map(HarvestingConfig::getSushiConfig)
            .map(SushiConfig::getServiceType)
            .orElse(null);

    if (Strings.isNullOrEmpty(serviceType)) {
      LOG.error("ServiceType is null or empty for providerId {}", provider.getId());
      return null;
    }

    ServiceLoader<ServiceEndpointProvider> loader =
        ServiceLoader.load(ServiceEndpointProvider.class);
    for (ServiceEndpointProvider p : loader) {
      if (p.getServiceType().equals(serviceType)) {
        return p.create(vertx, provider);
      }
    }

    LOG.error("No implementation found for serviceType '{}'", serviceType);
    return null;
  }

  /**
   * Returns a proxy for the given URI using the system's default {@link ProxySelector}.
   *
   * @param uri the URI to get a proxy for
   * @return an Optional containing the first proxy with a non-null address, or empty if none found
   */
  default Optional<Proxy> getProxy(URI uri) {
    return ProxySelector.getDefault().select(uri).stream()
        .filter(p -> p.address() != null)
        .findFirst();
  }

  /**
   * Returns Vert.x {@link ProxyOptions} for the given URL using the system's default proxy
   * settings.
   *
   * @param url the URL to get proxy options for
   * @return an Optional containing ProxyOptions if a proxy is configured, or empty if no proxy is
   *     needed or the URL is null/invalid
   */
  default Optional<ProxyOptions> getProxyOptions(String url) {
    if (url == null) {
      return Optional.empty();
    }
    try {
      return getProxy(new URI(url))
          .map(
              p -> {
                InetSocketAddress addr = (InetSocketAddress) p.address();
                return new ProxyOptions()
                    .setHost(addr.getHostString())
                    .setPort(addr.getPort())
                    .setType(ProxyType.HTTP);
              });
    } catch (URISyntaxException e) {
      LOG.error("Error getting proxy for URL '{}': {}", url, e.getMessage());
      return Optional.empty();
    }
  }

  /**
   * Returns this endpoint's own strategy for failed fetches, if it has one. Override it to
   * customize the handling; by default the harvester uses its own strategy.
   *
   * @param provider the provider failed reports are created for
   * @return this endpoint's error handling strategy, or empty to use the harvester's default
   */
  default Optional<ErrorHandlingStrategy> getErrorHandlingStrategy(UsageDataProvider provider) {
    return Optional.empty();
  }
}
