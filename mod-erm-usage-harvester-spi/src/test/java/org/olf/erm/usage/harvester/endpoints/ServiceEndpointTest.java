package org.olf.erm.usage.harvester.endpoints;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.vertx.core.Vertx;
import io.vertx.core.net.ProxyOptions;
import io.vertx.core.net.ProxyType;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.folio.rest.jaxrs.model.HarvestingConfig;
import org.folio.rest.jaxrs.model.SushiConfig;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.olf.erm.usage.harvester.endpoints.CounterApiException.CounterExceptionDelivery;

@SuppressWarnings("resource")
class ServiceEndpointTest {

  private final ProxySelector originalProxySelector = ProxySelector.getDefault();
  private final ServiceEndpoint serviceEndpoint = new TestProviderImpl();

  private static final UsageDataProvider provider = providerWithServiceType("TestProviderType");
  private static Vertx vertx;

  @BeforeAll
  static void beforeAll() {
    vertx = Vertx.vertx();
  }

  @AfterAll
  static void afterAll() {
    vertx.close().await();
  }

  @AfterEach
  void tearDown() {
    ProxySelector.setDefault(originalProxySelector);
  }

  @Test
  void testGetAvailableProviders() {
    List<ServiceEndpointProvider> list = ServiceEndpoint.getAvailableProviders();
    assertThat(list).hasSize(1);
    assertThat(list.getFirst().getServiceName()).isEqualTo("TestProviderName");
    assertThat(list.getFirst().getServiceType()).isEqualTo("TestProviderType");
  }

  private static UsageDataProvider providerWithServiceType(String serviceType) {
    return new UsageDataProvider()
        .withHarvestingConfig(
            new HarvestingConfig().withSushiConfig(new SushiConfig().withServiceType(serviceType)));
  }

  @Test
  void testCreateNoServiceType() {
    assertThat(ServiceEndpoint.create(vertx, providerWithServiceType(""))).isNull();
    assertThat(ServiceEndpoint.create(vertx, providerWithServiceType(null))).isNull();
  }

  @Test
  void testCreateNoImplFound() {
    ServiceEndpoint sep =
        ServiceEndpoint.create(vertx, providerWithServiceType("TestProviderType2"));
    assertThat(sep).isNull();
  }

  @Test
  void testCreateOk() {
    ServiceEndpoint sep = ServiceEndpoint.create(vertx, provider);
    assertThat(sep).isInstanceOf(TestProviderImpl.class);
  }

  @Test
  void testCreateNoHarvesterConfig() {
    ServiceEndpoint sep = ServiceEndpoint.create(vertx, new UsageDataProvider());
    assertThat(sep).isNull();
  }

  @Test
  void testCreateNoSushiConfig() {
    ServiceEndpoint sep =
        ServiceEndpoint.create(
            vertx, new UsageDataProvider().withHarvestingConfig(new HarvestingConfig()));
    assertThat(sep).isNull();
  }

  @Test
  void testGetProxyOptionsReturnsEmptyWhenUrlIsNull() {
    Optional<ProxyOptions> result = serviceEndpoint.getProxyOptions(null);
    assertThat(result).isEmpty();
  }

  @Test
  void testGetProxyOptionsReturnsEmptyWhenUrlIsInvalid() {
    Optional<ProxyOptions> result = serviceEndpoint.getProxyOptions("not a valid url ://");
    assertThat(result).isEmpty();
  }

  @Test
  void testGetProxyOptionsReturnsEmptyWhenNoProxyConfigured() {
    ProxySelector.setDefault(new NoProxySelector());
    Optional<ProxyOptions> result = serviceEndpoint.getProxyOptions("http://example.com");
    assertThat(result).isEmpty();
  }

  @Test
  void testGetProxyOptionsReturnsProxyOptionsWhenConfigured() {
    ProxySelector.setDefault(new TestProxySelector("proxy.example.com", 8080));
    Optional<ProxyOptions> result = serviceEndpoint.getProxyOptions("http://example.com");
    assertThat(result).isPresent();
    ProxyOptions proxyOptions = result.get();
    assertThat(proxyOptions.getHost()).isEqualTo("proxy.example.com");
    assertThat(proxyOptions.getPort()).isEqualTo(8080);
    assertThat(proxyOptions.getType()).isEqualTo(ProxyType.HTTP);
  }

  /** ProxySelector that returns no proxy. */
  private static class NoProxySelector extends ProxySelector {
    @Override
    public List<Proxy> select(URI uri) {
      return Collections.singletonList(Proxy.NO_PROXY);
    }

    @Override
    public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
      // no-op
    }
  }

  /** ProxySelector that returns a configured HTTP proxy. */
  private static class TestProxySelector extends ProxySelector {
    private final String host;
    private final int port;

    TestProxySelector(String host, int port) {
      this.host = host;
      this.port = port;
    }

    @Override
    public List<Proxy> select(URI uri) {
      return Collections.singletonList(
          new Proxy(Proxy.Type.HTTP, new InetSocketAddress(host, port)));
    }

    @Override
    public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
      // no-op
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://h",
        "HTTP://h/r5",
        "https://h:65535/r5/",
        "http://h:1",
        "http://h:/r5",
        "http://my_host/r5",
        "http://[::1]:8080/r5",
        "http://user:pw@h/r5"
      })
  void testRequireValidServiceUrlAccepts(String url) {
    assertThatCode(() -> ServiceEndpoint.requireValidServiceUrl(url)).doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://h:99999/r5",
        "http://h:65536/r5",
        "http://h:0/r5",
        "http:///r5",
        "http://:8080/r5",
        "http://a b/r5",
        "http://h/r5 ",
        " http://h/r5",
        "http://h/a|b",
        "localhost",
        "ftp://h/r5",
        ""
      })
  void testRequireValidServiceUrlRejects(String url) {
    assertThatThrownBy(() -> ServiceEndpoint.requireValidServiceUrl(url))
        .isInstanceOf(InvalidServiceURLException.class)
        .hasMessageStartingWith("Invalid Service URL: '")
        .hasNoCause();
  }

  private static final String COUNTER_BODY = "{\"Code\":2010,\"Message\":\"Not Authorized\"}";

  @Test
  void testCreateErrorResponseExceptionCounterExceptionBodyReturnsCounterApiException() {
    assertThat(ServiceEndpoint.createErrorResponseException(403, "Forbidden", COUNTER_BODY))
        .isInstanceOfSatisfying(
            CounterApiException.class,
            e -> {
              assertThat(e.delivery()).isEqualTo(CounterExceptionDelivery.BARE_ERROR_STATUS);
              assertThat(e.codes()).containsExactly(2010);
              assertThat(e).hasMessage("HTTP 403: Forbidden - " + COUNTER_BODY);
            });
  }

  @Test
  void
      testCreateErrorResponseExceptionCounterExceptionBodyWithStatus429ReturnsCounterApiException() {
    assertThat(ServiceEndpoint.createErrorResponseException(429, "Too Many Requests", COUNTER_BODY))
        .isInstanceOfSatisfying(
            CounterApiException.class, e -> assertThat(e.statusCode()).isEqualTo(429));
  }

  @Test
  void
      testCreateErrorResponseExceptionStatus429WithoutCounterBodyReturnsTooManyRequestsException() {
    assertThat(ServiceEndpoint.createErrorResponseException(429, "Too Many Requests", ""))
        .isInstanceOf(TooManyRequestsException.class);
  }

  @Test
  void
      testCreateErrorResponseExceptionOtherStatusWithoutCounterBodyReturnsServiceEndpointException() {
    assertThat(
            ServiceEndpoint.createErrorResponseException(500, "Internal Server Error", "<html/>"))
        .isInstanceOfSatisfying(
            ServiceEndpointException.class,
            e -> {
              assertThat(e).hasMessage("HTTP 500: Internal Server Error - <html/>");
              assertThat(e.getResponseBody()).isEqualTo("<html/>");
            });
  }
}
