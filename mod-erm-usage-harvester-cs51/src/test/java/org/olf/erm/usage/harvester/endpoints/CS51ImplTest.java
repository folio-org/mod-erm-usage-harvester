package org.olf.erm.usage.harvester.endpoints;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.olf.erm.usage.harvester.endpoints.CS51Impl.ATTRIBUTES_TO_SHOW_DR;
import static org.olf.erm.usage.harvester.endpoints.CS51Impl.ATTRIBUTES_TO_SHOW_IR;
import static org.olf.erm.usage.harvester.endpoints.CS51Impl.ATTRIBUTES_TO_SHOW_PR;
import static org.olf.erm.usage.harvester.endpoints.CS51Impl.ATTRIBUTES_TO_SHOW_TR;
import static org.olf.erm.usage.harvester.endpoints.CounterApiException.CounterExceptionDelivery.BARE_ERROR_STATUS;
import static org.olf.erm.usage.harvester.endpoints.CounterApiException.CounterExceptionDelivery.BARE_SUCCESS_STATUS;
import static org.olf.erm.usage.harvester.endpoints.CounterApiException.CounterExceptionDelivery.REPORT_HEADER;
import static org.olf.erm.usage.harvester.endpoints.InvalidServiceURLException.MSG_INVALID_SERVICE_URL;
import static org.olf.erm.usage.harvester.endpoints.UnsupportedReportTypeException.MSG_UNSUPPORTED_REPORT_TYPE;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import io.vertx.core.json.Json;
import io.vertx.junit5.RunTestOnContext;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Proxy.Type;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.folio.rest.jaxrs.model.HarvestingConfig;
import org.folio.rest.jaxrs.model.SushiConfig;
import org.folio.rest.jaxrs.model.SushiCredentials;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.olf.erm.usage.harvester.endpoints.CounterApiException.CounterExceptionDelivery;

@ExtendWith(VertxExtension.class)
@SuppressWarnings("resource")
class CS51ImplTest {

  @RegisterExtension
  private static final WireMockExtension SERVICE_MOCK =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  @RegisterExtension
  private static final WireMockExtension PROXY_MOCK =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  @RegisterExtension
  private static final RunTestOnContext RUN_TEST_ON_CONTEXT = new RunTestOnContext();

  private static final String REQUESTOR_ID = "reqId123";
  private static final String API_KEY = "apiKey123";
  private static final String PLATFORM = "platform123";
  private static final String REPORT_RELEASE = "5.1";
  private static final String BASE_PATH = "/r51/reports/";
  private static final String PATH_TR = BASE_PATH + "tr";
  private static final String ATTRIBUTES_TO_SHOW = "attributes_to_show";
  private static final String CUSTOMER_ID = "custId123";
  private static final String BEGIN_DATE = "2022-01";
  private static final String END_DATE = "2022-03";
  private static final String REPORT_TR = "TR";
  private static final String MSG_USAGE_NOT_READY = "Usage Not Ready for Requested Dates";
  private static final String MSG_UNRECOGNIZED_FIELD = "Unrecognized field \"Database\"";
  private static final String NEW_REGISTRY_DOMAIN = "registry.countermetrics.org";
  private static final String OLD_REGISTRY_DOMAIN = "registry.projectcounter.org";
  private static UsageDataProvider provider;

  @BeforeAll
  static void beforeAll() {
    provider =
        new UsageDataProvider()
            .withId("519803f7-4f5e-4224-8eda-9d56ef2af48a")
            .withSushiCredentials(
                new SushiCredentials()
                    .withCustomerId(CUSTOMER_ID)
                    .withRequestorId(REQUESTOR_ID)
                    .withApiKey(API_KEY)
                    .withPlatform(PLATFORM))
            .withHarvestingConfig(
                new HarvestingConfig()
                    .withReportRelease(REPORT_RELEASE)
                    .withSushiConfig(
                        new SushiConfig()
                            .withServiceUrl(SERVICE_MOCK.getRuntimeInfo().getHttpBaseUrl())));
  }

  private static Stream<Entry<String, Map<String, String>>> testRequestParametersProvider() {
    return Stream.of(
        Map.entry(REPORT_TR, Map.of(ATTRIBUTES_TO_SHOW, ATTRIBUTES_TO_SHOW_TR)),
        Map.entry("PR", Map.of(ATTRIBUTES_TO_SHOW, ATTRIBUTES_TO_SHOW_PR)),
        Map.entry("DR", Map.of(ATTRIBUTES_TO_SHOW, ATTRIBUTES_TO_SHOW_DR)),
        Map.entry(
            "IR",
            Map.of(ATTRIBUTES_TO_SHOW, ATTRIBUTES_TO_SHOW_IR, "include_parent_details", "True")));
  }

  @ParameterizedTest
  @MethodSource("testRequestParametersProvider")
  void testRequestParameters(
      Entry<String, Map<String, String>> params, VertxTestContext testContext) {
    String path = BASE_PATH + params.getKey().toLowerCase();
    SERVICE_MOCK.stubFor(get(urlPathEqualTo(path)).willReturn(aResponse().withStatus(404)));

    RequestPatternBuilder requestPatternBuilder =
        getRequestedFor(urlPathEqualTo(path))
            .withQueryParam("begin_date", equalTo(BEGIN_DATE))
            .withQueryParam("end_date", equalTo(END_DATE))
            .withQueryParam("customer_id", equalTo(CUSTOMER_ID))
            .withQueryParam("requestor_id", equalTo(REQUESTOR_ID))
            .withQueryParam("api_key", equalTo(API_KEY))
            .withQueryParam("platform", equalTo(PLATFORM));
    params.getValue().forEach((k, v) -> requestPatternBuilder.withQueryParam(k, equalTo(v)));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(params.getKey(), BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(() -> SERVICE_MOCK.verify(1, requestPatternBuilder))
                    .completeNow());
  }

  @Test
  void testUnsupportedReport(VertxTestContext testContext) {
    String reportName = "XY";
    String path = BASE_PATH + reportName.toLowerCase();
    SERVICE_MOCK.stubFor(get(urlPathEqualTo(path)).willReturn(aResponse().withStatus(404)));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(reportName, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          SERVICE_MOCK.verify(0, getRequestedFor(urlPathEqualTo(path)));
                          assertThat(ar.failed()).isTrue();
                          assertThat(ar.cause())
                              .isInstanceOf(UnsupportedReportTypeException.class)
                              .hasMessage(String.format(MSG_UNSUPPORTED_REPORT_TYPE, reportName));
                        })
                    .completeNow());
  }

  @Test
  void testInvalidServiceUrl() {
    var serviceUrlStr = "localhost";
    var invalidProvider =
        new UsageDataProvider()
            .withSushiCredentials(new SushiCredentials())
            .withHarvestingConfig(
                new HarvestingConfig()
                    .withSushiConfig(new SushiConfig().withServiceUrl(serviceUrlStr)));
    var vertx = RUN_TEST_ON_CONTEXT.vertx();
    assertThatThrownBy(() -> new CS51Impl(vertx, invalidProvider))
        .isInstanceOf(InvalidServiceURLException.class)
        .hasMessage(String.format(MSG_INVALID_SERVICE_URL, serviceUrlStr));
  }

  @ParameterizedTest
  @ValueSource(strings = {"http://h:99999/r5", "http://h/a|b"})
  void testConstructorRejectsInvalidServiceUrl(String serviceUrl) {
    var invalidProvider = copyOfProvider();
    invalidProvider.getHarvestingConfig().getSushiConfig().setServiceUrl(serviceUrl);

    assertCreationFails(
        invalidProvider,
        InvalidServiceURLException.class,
        "Invalid Service URL: '" + serviceUrl + "'");
  }

  @Test
  void testConstructorChecksServiceUrlBeforeProxyLookup() {
    var invalidProvider = copyOfProvider();
    invalidProvider.getHarvestingConfig().getSushiConfig().setServiceUrl("http:///r5");
    ProxySelector defaultProxySelector = ProxySelector.getDefault();
    try {
      ProxySelector.setDefault(
          new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
              throw new AssertionError("proxy lookup");
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
              // no-op
            }
          });

      assertCreationFails(
          invalidProvider, InvalidServiceURLException.class, "Invalid Service URL: 'http:///r5'");
    } finally {
      ProxySelector.setDefault(defaultProxySelector);
    }
  }

  private static Stream<Arguments> missingSettings() {
    return Stream.of(
        missingSetting("id", p -> p.setId(null)),
        missingSetting("sushiCredentials", p -> p.setSushiCredentials(null)),
        missingSetting(
            "sushiCredentials.customerId", p -> p.getSushiCredentials().setCustomerId(null)),
        missingSetting("harvestingConfig", p -> p.setHarvestingConfig(null)),
        missingSetting(
            "harvestingConfig.reportRelease", p -> p.getHarvestingConfig().setReportRelease(null)),
        missingSetting(
            "harvestingConfig.sushiConfig", p -> p.getHarvestingConfig().setSushiConfig(null)),
        missingSetting(
            "harvestingConfig.sushiConfig.serviceUrl",
            p -> p.getHarvestingConfig().getSushiConfig().setServiceUrl(null)));
  }

  private static Arguments missingSetting(String path, Consumer<UsageDataProvider> removeSetting) {
    return Arguments.of(path, removeSetting);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("missingSettings")
  void testConstructorNamesMissingSetting(String path, Consumer<UsageDataProvider> removeSetting) {
    var incompleteProvider = copyOfProvider();
    removeSetting.accept(incompleteProvider);

    assertCreationFails(incompleteProvider, NullPointerException.class, path + " is required");
  }

  private static UsageDataProvider copyOfProvider() {
    return Json.decodeValue(Json.encode(provider), UsageDataProvider.class);
  }

  private static void assertCreationFails(
      UsageDataProvider provider, Class<? extends Throwable> type, String message) {
    var vertx = RUN_TEST_ON_CONTEXT.vertx();
    assertThatThrownBy(() -> new CS51Impl(vertx, provider)).isInstanceOf(type).hasMessage(message);
  }

  @Test
  void testConstructorWithoutVertxThrows() {
    assertThatThrownBy(() -> new CS51Impl(null, provider)).isInstanceOf(NullPointerException.class);
  }

  @Test
  void testCloseClosesWebClient() {
    SERVICE_MOCK.stubFor(get(urlPathEqualTo(PATH_TR)).willReturn(aResponse().withStatus(404)));

    CS51Impl endpoint = new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider);
    endpoint.close();
    endpoint.close(); // closing twice must not throw

    assertThatThrownBy(() -> endpoint.fetchReport(REPORT_TR, BEGIN_DATE, END_DATE))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Client is closed");
    SERVICE_MOCK.verify(0, getRequestedFor(urlPathEqualTo(PATH_TR)));
  }

  private static String readBodyFile(String name) throws IOException {
    try (InputStream is = CS51ImplTest.class.getResourceAsStream("/__files/" + name)) {
      return new String(is.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @ParameterizedTest(name = "useOldRegistryDomain={0}")
  @ValueSource(booleans = {false, true})
  void testReceiveValidReport(boolean useOldRegistryDomain, VertxTestContext testContext)
      throws IOException {
    String body = readBodyFile("TR.json");
    if (useOldRegistryDomain) {
      assertThat(body).contains(NEW_REGISTRY_DOMAIN);
      body = body.replace(NEW_REGISTRY_DOMAIN, OLD_REGISTRY_DOMAIN);
    }
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR)).willReturn(aResponse().withStatus(200).withBody(body)));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.succeeded()).isTrue();
                          assertThat(ar.result())
                              .satisfies(
                                  r -> {
                                    assertThat(r)
                                        .extracting("yearMonth")
                                        .containsExactly("2022-01", "2022-02", "2022-03");
                                    assertThat(r).extracting("release").containsOnly("5.1");
                                    assertThat(r).extracting("reportName").containsOnly("TR");
                                    assertThat(r)
                                        .extracting("providerId")
                                        .containsOnly(provider.getId());
                                    assertThat(r)
                                        .extracting("downloadTime")
                                        .doesNotContainNull()
                                        .allMatch(
                                            time -> time.equals(r.getFirst().getDownloadTime()));
                                    assertThat(r).extracting("report").doesNotContainNull();
                                    assertThat(r).extracting("failedAttempts").containsOnlyNulls();
                                  });
                        })
                    .completeNow());
  }

  @Test
  void testReceiveValidReportWithException(VertxTestContext testContext) {
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR))
            .willReturn(aResponse().withStatus(200).withBodyFile("TR_with_exception.json")));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.succeeded()).isFalse();
                          assertCounterApiException(ar.cause(), REPORT_HEADER, 3031);
                          assertThat(ar.cause()).hasMessageContaining(MSG_USAGE_NOT_READY);
                        })
                    .completeNow());
  }

  @Test
  void testReceiveBareExceptionWithStatus200(VertxTestContext testContext) throws IOException {
    String body = readBodyFile("Exception_2010.json");
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR)).willReturn(aResponse().withStatus(200).withBody(body)));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.succeeded()).isFalse();
                          assertCounterApiException(ar.cause(), BARE_SUCCESS_STATUS, 2010);
                          assertThat(ar.cause()).hasMessage(body);
                        })
                    .completeNow());
  }

  @Test
  void testReceiveReportWithTooManyRequestsExceptionInHeader(VertxTestContext testContext)
      throws IOException {
    String body = readBodyFile("TR_with_exception.json").replace("3031", "1020");
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR)).willReturn(aResponse().withStatus(200).withBody(body)));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.succeeded()).isFalse();
                          assertCounterApiException(ar.cause(), REPORT_HEADER, 1020);
                        })
                    .completeNow());
  }

  @Test
  void testReceiveReportWithNonStandardExceptionMessageInHeader(VertxTestContext testContext)
      throws IOException {
    String body =
        readBodyFile("TR_with_exception.json")
            .replace(MSG_USAGE_NOT_READY, "Custom provider message");
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR)).willReturn(aResponse().withStatus(200).withBody(body)));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.succeeded()).isFalse();
                          assertCounterApiException(ar.cause(), REPORT_HEADER, 3031);
                          assertThat(ar.cause()).hasMessageContaining("Custom provider message");
                        })
                    .completeNow());
  }

  @Test
  void testReceiveReportWithHeaderExceptionWithoutCode(VertxTestContext testContext)
      throws IOException {
    String body = readBodyFile("TR_with_exception.json").replace("\"Code\": 3031,", "");
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR)).willReturn(aResponse().withStatus(200).withBody(body)));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.succeeded()).isFalse();
                          assertCounterApiException(ar.cause(), REPORT_HEADER);
                          assertThat(ar.cause())
                              .hasMessageContaining("Usage Not Ready for Requested Dates");
                        })
                    .completeNow());
  }

  @Test
  void testReceiveInvalidReport(VertxTestContext testContext) {
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR))
            .willReturn(aResponse().withStatus(200).withBodyFile("TR_invalid.json")));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.succeeded()).isFalse();
                          assertThat(ar.cause())
                              .isInstanceOf(InvalidReportException.class)
                              .hasMessageContaining(MSG_UNRECOGNIZED_FIELD);
                        })
                    .completeNow());
  }

  @Test
  void testTooManyRequestsException(VertxTestContext testContext) {
    SERVICE_MOCK.stubFor(get(urlPathEqualTo(PATH_TR)).willReturn(aResponse().withStatus(429)));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.failed()).isTrue();
                          assertThat(ar.cause()).isInstanceOf(TooManyRequestsException.class);
                        })
                    .completeNow());
  }

  @Test
  void test403Response(VertxTestContext testContext) {
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR))
            .willReturn(aResponse().withStatus(403).withBodyFile("Exception_2010.json")));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.failed()).isTrue();
                          assertCounterApiException(ar.cause(), BARE_ERROR_STATUS, 2010);
                          assertThat(ar.cause())
                              .hasMessageContaining(
                                  "Requestor is Not Authorized to Access Usage for Institution");
                        })
                    .completeNow());
  }

  @Test
  void test404ResponseWithBody(VertxTestContext testContext) {
    String errorBody =
        "{\"Severity\":\"Error\",\"Code\":3030,\"Message\":\"No Usage Available for Requested"
            + " Dates\"}";
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR)).willReturn(aResponse().withStatus(404).withBody(errorBody)));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.failed()).isTrue();
                          assertCounterApiException(ar.cause(), BARE_ERROR_STATUS, 3030);
                          assertThat(ar.cause())
                              .isInstanceOfSatisfying(
                                  CounterApiException.class,
                                  ex -> {
                                    assertThat(ex).hasMessage("HTTP 404: Not Found - " + errorBody);
                                    assertThat(ex.statusCode()).isEqualTo(404);
                                  });
                        })
                    .completeNow());
  }

  @Test
  void test404ResponseWithEmptyBody(VertxTestContext testContext) {
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR)).willReturn(aResponse().withStatus(404).withBody("")));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.failed()).isTrue();
                          assertThat(ar.cause())
                              .isInstanceOfSatisfying(
                                  ServiceEndpointException.class,
                                  ex -> {
                                    assertThat(ex).hasMessage("HTTP 404: Not Found - [no body]");
                                    assertThat(ex.getStatusCode()).isEqualTo(404);
                                    assertThat(ex.getResponseBody()).isEqualTo("[no body]");
                                  });
                        })
                    .completeNow());
  }

  @Test
  void test500ResponseWithHtmlBody(VertxTestContext testContext) {
    String htmlBody = "<!DOCTYPE html><html><body>Internal Server Error</body></html>";
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR)).willReturn(aResponse().withStatus(500).withBody(htmlBody)));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.failed()).isTrue();
                          assertThat(ar.cause())
                              .isInstanceOfSatisfying(
                                  ServiceEndpointException.class,
                                  ex -> {
                                    assertThat(ex)
                                        .hasMessage("HTTP 500: Server Error - " + htmlBody);
                                    assertThat(ex.getStatusCode()).isEqualTo(500);
                                    assertThat(ex.getResponseBody()).isEqualTo(htmlBody);
                                  });
                        })
                    .completeNow());
  }

  @Test
  void testResponseBodyAbbreviation(VertxTestContext testContext) {
    String longBody = "A".repeat(2500);
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR)).willReturn(aResponse().withStatus(404).withBody(longBody)));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.failed()).isTrue();
                          assertThat(ar.cause())
                              .isInstanceOfSatisfying(
                                  ServiceEndpointException.class,
                                  ex -> {
                                    String expectedMessage =
                                        "HTTP 404: Not Found - " + "A".repeat(1997) + "...";
                                    assertThat(ex).hasMessage(expectedMessage);
                                    assertThat(ex.getStatusCode()).isEqualTo(404);
                                    assertThat(ex.getResponseBody()).isEqualTo(longBody);
                                    assertThat(ex.getResponseBody()).hasSize(2500);
                                  });
                        })
                    .completeNow());
  }

  @Test
  void testFetchReportWithAdditionalAttributes(VertxTestContext testContext) {
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR))
            .willReturn(
                aResponse().withStatus(200).withBodyFile("TR_with_additional_attributes.json")));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar ->
                testContext
                    .verify(
                        () -> {
                          assertThat(ar.succeeded()).isFalse();
                          assertThat(ar.cause())
                              .isInstanceOf(InvalidReportException.class)
                              .hasMessageContaining("Unrecognized field");
                        })
                    .completeNow());
  }

  @Test
  void testProxy(VertxTestContext testContext) {
    ProxySelector defaultProxySelector = ProxySelector.getDefault();
    try {
      ProxySelector.setDefault(
          new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
              return Collections.singletonList(
                  new Proxy(Type.HTTP, new InetSocketAddress("localhost", PROXY_MOCK.getPort())));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
              // no-op
            }
          });

      PROXY_MOCK.stubFor(get(urlPathEqualTo(PATH_TR)).willReturn(aResponse().withStatus(404)));

      new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
          .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
          .onComplete(
              ar ->
                  testContext
                      .verify(
                          () -> {
                            PROXY_MOCK.verify(1, getRequestedFor(urlPathEqualTo(PATH_TR)));
                            SERVICE_MOCK.verify(0, getRequestedFor(urlPathEqualTo(PATH_TR)));
                          })
                      .completeNow());
    } finally {
      ProxySelector.setDefault(defaultProxySelector);
    }
  }

  @Test
  void testTrailingSlashRedirect(final VertxTestContext testContext) {
    // The redirect path
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR))
            .willReturn(aResponse().withStatus(301).withHeader("Location", PATH_TR + "/")));

    // The happy path
    SERVICE_MOCK.stubFor(
        get(urlPathEqualTo(PATH_TR + "/"))
            .willReturn(aResponse().withStatus(200).withBodyFile("TR.json")));

    new CS51Impl(RUN_TEST_ON_CONTEXT.vertx(), provider)
        .fetchReport(REPORT_TR, BEGIN_DATE, END_DATE)
        .onComplete(
            ar -> {
              testContext
                  .verify(
                      () -> {
                        assertThat(ar.succeeded()).isTrue();
                        // The URL we actually called
                        SERVICE_MOCK.verify(1, getRequestedFor(urlPathEqualTo(PATH_TR)));
                        // The URL we got redirected to
                        SERVICE_MOCK.verify(1, getRequestedFor(urlPathEqualTo(PATH_TR + "/")));
                      })
                  .completeNow();
            });
  }

  private static void assertCounterApiException(
      Throwable t, CounterExceptionDelivery delivery, Integer... codes) {
    assertThat(t)
        .isInstanceOfSatisfying(
            CounterApiException.class,
            e -> {
              assertThat(e.delivery()).isEqualTo(delivery);
              assertThat(e.codes()).containsExactly(codes);
            });
  }
}
