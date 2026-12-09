package org.olf.erm.usage.harvester;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.moreThanOrExactly;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.folio.rest.impl.ErmUsageHarvesterAPI.TABLE_NAME_JOBS;
import static org.olf.erm.usage.harvester.TestUtil.ENTITLEMENTS_URL_PATTERN;
import static org.olf.erm.usage.harvester.TestUtil.shutdownSchedulers;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.FileSource;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformer;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.junit.WireMockRule;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.unit.TestContext;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.test.appender.ListAppender;
import org.apache.logging.log4j.message.Message;
import org.folio.okapi.common.XOkapiHeaders;
import org.folio.rest.RestVerticle;
import org.folio.rest.jaxrs.model.CounterReport;
import org.folio.rest.jaxrs.model.CounterReports;
import org.folio.rest.jaxrs.model.ErrorHandling;
import org.folio.rest.jaxrs.model.HarvestingConfig;
import org.folio.rest.jaxrs.model.HarvestingConfig.HarvestingStatus;
import org.folio.rest.jaxrs.model.JobInfo;
import org.folio.rest.jaxrs.model.Report;
import org.folio.rest.jaxrs.model.SushiConfig;
import org.folio.rest.jaxrs.model.SushiCredentials;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.folio.rest.jaxrs.model.UsageDataProviders;
import org.folio.rest.persist.Criteria.Criteria;
import org.folio.rest.persist.Criteria.Criterion;
import org.folio.rest.persist.PostgresClient;
import org.folio.rest.tools.utils.NetworkUtils;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.olf.erm.usage.harvester.client.ExtCounterReportsClientImpl;
import org.olf.erm.usage.harvester.client.ExtUsageDataProvidersClientImpl;
import org.olf.erm.usage.harvester.endpoints.WorkerVerticleITProviderGated;
import org.olf.erm.usage.harvester.endpoints.WorkerVerticleITProviderLifecycle;
import org.olf.erm.usage.harvester.endpoints.WorkerVerticleITProviderRetryLater;
import org.olf.erm.usage.harvester.endpoints.WorkerVerticleITProviderRetryOnce;
import org.olf.erm.usage.harvester.errorhandling.ErrorHandlingPgUtil;
import org.olf.erm.usage.harvester.periodic.RetryRunTestSupport;
import org.olf.erm.usage.harvester.periodic.SchedulingUtil;
import org.quartz.JobKey;
import org.quartz.SchedulerException;
import org.quartz.Trigger.TriggerState;
import org.quartz.impl.StdSchedulerFactory;

@RunWith(VertxUnitRunner.class)
public class HarvestingIT {

  private static final Vertx VERTX = Vertx.vertx();
  private static final String TENANT_A = "tenanta";
  private static final String TENANT_B = "tenantb";
  private static final Map<String, String> OKAPI_HEADERS = Map.of(XOkapiHeaders.TENANT, TENANT_A);
  private static final List<String> TENANTS = List.of(TENANT_A, TENANT_B);
  private static final String ERROR_HANDLING_TABLE = "error_handling";
  private static final String HARVESTER_PATH = "/erm-usage-harvester";
  private static final String HARVESTER_START_PATH = "/erm-usage-harvester/start";
  private static final long WAIT_TIMEOUT_MILLIS = 10000;
  private static final Map<String, List<UsageDataProvider>> TENANT_UDP_MAP = new HashMap<>();

  private static final String REPORTS_PATH = ExtCounterReportsClientImpl.PATH;
  private static final String PROVIDER_PATH = ExtUsageDataProvidersClientImpl.PATH;
  private static final Pattern PROVIDER_PATH_WITH_ID_PATTERN =
      Pattern.compile(PROVIDER_PATH + "/(.{8}-.{4}-.{4}-.{4}-.{12}).*");

  private static final ListAppender LIST_APPENDER = new ListAppender("listAppender");

  private static String okapiUrl;
  private static String restVerticleId;

  @ClassRule
  public static PostgresContainerRule pgContainerRule =
      new PostgresContainerRule(VERTX, TENANTS.toArray(String[]::new));

  @ClassRule
  public static WireMockRule baseRule =
      new WireMockRule(wireMockConfig().extensions(new UDPResponseTransformer()).dynamicPort());

  @ClassRule
  public static WireMockRule serviceProviderARule =
      new WireMockRule(wireMockConfig().dynamicPort());

  @ClassRule
  public static WireMockRule serviceProviderBRule =
      new WireMockRule(wireMockConfig().dynamicPort());

  private void resetTenantUDPMap() {
    TENANT_UDP_MAP.clear();
    UsageDataProvider udp1 =
        new UsageDataProvider()
            .withId("dcb0eec3-f63c-440b-adcd-acca2ec44f39")
            .withLabel("Provider A")
            .withHarvestingConfig(
                new HarvestingConfig()
                    .withRequestedReports(List.of("JR1"))
                    .withReportRelease("4")
                    .withHarvestingStart("2018-01")
                    .withHarvestingEnd("2020-04")
                    .withHarvestingStatus(HarvestingStatus.ACTIVE)
                    .withSushiConfig(
                        new SushiConfig()
                            .withServiceType("wvitp")
                            .withServiceUrl(serviceProviderARule.baseUrl())))
            .withSushiCredentials(
                new SushiCredentials()
                    .withApiKey("apiKey")
                    .withCustomerId("custId")
                    .withRequestorId("reqId"));
    UsageDataProvider udp2 =
        new UsageDataProvider()
            .withId("0e8ac1f3-dd68-45a1-9edc-c2c2c3699214")
            .withLabel("Provider B")
            .withHarvestingConfig(
                new HarvestingConfig()
                    .withRequestedReports(List.of("JR1"))
                    .withReportRelease("4")
                    .withHarvestingStart("2018-01")
                    .withHarvestingEnd("2020-04")
                    .withHarvestingStatus(HarvestingStatus.ACTIVE)
                    .withSushiConfig(
                        new SushiConfig()
                            .withServiceType("wvitp")
                            .withServiceUrl(serviceProviderBRule.baseUrl())))
            .withSushiCredentials(
                new SushiCredentials()
                    .withApiKey("apiKey")
                    .withCustomerId("custId")
                    .withRequestorId("reqId"));
    TENANT_UDP_MAP.put(TENANT_A, new ArrayList<>(List.of(udp1, udp2)));
  }

  @BeforeClass
  public static void beforeClass(TestContext context) throws SchedulerException {
    // start from a fresh default scheduler, whatever earlier ITs left behind
    shutdownSchedulers();
    okapiUrl = baseRule.baseUrl();
    int httpPort = NetworkUtils.nextFreePort();

    JsonObject cfg = new JsonObject().put("okapiUrl", okapiUrl).put("http.port", httpPort);

    baseRule.stubFor(
        get(urlMatching(HARVESTER_PATH + "/.*"))
            .willReturn(aResponse().proxiedFrom("http://localhost:" + httpPort)));

    JsonArray entitlementsResponse =
        TENANTS.stream().collect(JsonArray::new, JsonArray::add, JsonArray::addAll);
    baseRule.stubFor(
        get(urlPathMatching(ENTITLEMENTS_URL_PATTERN))
            .willReturn(
                aResponse().withStatus(200).withBody(entitlementsResponse.encodePrettily())));

    baseRule.stubFor(
        get(urlMatching(PROVIDER_PATH + "/.*"))
            .willReturn(aResponse().withTransformers("UDPResponseTransformer")));

    baseRule.stubFor(
        put(urlMatching(PROVIDER_PATH + "/.*")).willReturn(aResponse().withStatus(204)));

    // add listAppender to root logger
    org.apache.logging.log4j.core.Logger root =
        (org.apache.logging.log4j.core.Logger) LogManager.getRootLogger();
    LIST_APPENDER.start();
    root.addAppender(LIST_APPENDER);

    VERTX
        .deployVerticle(RestVerticle.class.getName(), new DeploymentOptions().setConfig(cfg))
        .onComplete(context.asyncAssertSuccess(id -> restVerticleId = id));
  }

  @AfterClass
  public static void afterClass() throws SchedulerException {
    shutdownSchedulers();
  }

  @Before
  public void before() {
    resetTenantUDPMap();
    deleteErrorHandling();
    baseRule.resetRequests();
    serviceProviderARule.resetRequests();
    serviceProviderBRule.resetRequests();

    baseRule.stubFor(
        get(urlPathEqualTo(PROVIDER_PATH))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        Json.encodePrettily(
                            new UsageDataProviders()
                                .withUsageDataProviders(TENANT_UDP_MAP.get(TENANT_A))
                                .withTotalRecords(TENANT_UDP_MAP.get(TENANT_A).size())))));

    baseRule.stubFor(
        get(urlPathEqualTo(REPORTS_PATH))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        Json.encodePrettily(
                            new CounterReports()
                                .withCounterReports(Collections.emptyList())
                                .withTotalRecords(0)))));

    baseRule.stubFor(post(urlPathEqualTo(REPORTS_PATH)).willReturn(aResponse().withStatus(201)));

    serviceProviderARule.stubFor(
        get(anyUrl())
            .willReturn(aResponse().withStatus(200).withBody(Json.encodePrettily(new Report()))));

    serviceProviderBRule.stubFor(
        get(anyUrl())
            .willReturn(aResponse().withStatus(200).withBody(Json.encodePrettily(new Report()))));

    LIST_APPENDER.clear(); // reset ListAppender
  }

  @After
  public void after(TestContext context) throws SchedulerException {
    try {
      StdSchedulerFactory.getDefaultScheduler().clear();
      waitForLeftoverHarvest();
    } finally {
      undeployHarvestWorkers(context);
    }
  }

  @Test
  public void testNumberOfRequestsMadeForTenant() {
    given().headers(OKAPI_HEADERS).get(okapiUrl + HARVESTER_START_PATH).then().statusCode(200);

    waitForHarvestToFinish();

    serviceProviderARule.verify(3, getRequestedFor(urlPathEqualTo("/")));
    serviceProviderARule.verify(
        1,
        getRequestedFor(urlPathEqualTo("/"))
            .withQueryParam("report", equalTo("JR1"))
            .withQueryParam("begin", equalTo("2020-01-01"))
            .withQueryParam("end", equalTo("2020-04-30")));
    serviceProviderBRule.verify(3, getRequestedFor(urlPathEqualTo("/")));
    serviceProviderBRule.verify(
        1,
        getRequestedFor(urlPathEqualTo("/"))
            .withQueryParam("report", equalTo("JR1"))
            .withQueryParam("begin", equalTo("2020-01-01"))
            .withQueryParam("end", equalTo("2020-04-30")));
    baseRule.verify(
        2,
        postRequestedFor(urlEqualTo(REPORTS_PATH))
            .withRequestBody(matchingJsonPath("$.report.month", equalTo("2020-03"))));
    baseRule.verify(28 * 2, postRequestedFor(urlEqualTo(REPORTS_PATH)));
    baseRule.verify(2, putRequestedFor(urlMatching(PROVIDER_PATH + "/.*")));
  }

  @Test
  public void testNumberOfRequestsMadeForProviderWithErrors() {
    TENANT_UDP_MAP
        .get(TENANT_A)
        .forEach(udp -> udp.getHarvestingConfig().getSushiConfig().setServiceType("wvitp2"));

    given()
        .headers(OKAPI_HEADERS)
        .get(okapiUrl + HARVESTER_START_PATH + "/dcb0eec3-f63c-440b-adcd-acca2ec44f39")
        .then()
        .statusCode(200);

    waitForHarvestToFinish();

    serviceProviderARule.verify(3 + 12, getRequestedFor(urlPathEqualTo("/")));
    serviceProviderARule.verify(
        1,
        getRequestedFor(urlPathEqualTo("/"))
            .withQueryParam("report", equalTo("JR1"))
            .withQueryParam("begin", equalTo("2018-03-01"))
            .withQueryParam("end", equalTo("2018-03-31")));
    serviceProviderBRule.verify(0, getRequestedFor(urlPathEqualTo("/")));
    baseRule.verify(28, postRequestedFor(urlEqualTo(REPORTS_PATH)));
    baseRule.verify(
        1,
        postRequestedFor(urlEqualTo(REPORTS_PATH))
            .withRequestBody(matchingJsonPath("$.report.month", equalTo("2020-03"))));
    baseRule.verify(
        1,
        postRequestedFor(urlEqualTo(REPORTS_PATH))
            .withRequestBody(matchingJsonPath("$.report", absent()))
            .withRequestBody(
                matchingJsonPath("$.failedReason", matching("Report not valid:.*2018-03"))));
    baseRule.verify(1, putRequestedFor(urlMatching(PROVIDER_PATH + "/.*")));
  }

  @Test
  public void testNumberOfRequestsMadeForProviderWithTooManyRequestsError() {
    TENANT_UDP_MAP
        .get(TENANT_A)
        .forEach(udp -> udp.getHarvestingConfig().getSushiConfig().setServiceType("wvitp3"));

    given()
        .headers(OKAPI_HEADERS)
        .get(okapiUrl + HARVESTER_START_PATH + "/dcb0eec3-f63c-440b-adcd-acca2ec44f39")
        .then()
        .statusCode(200);

    waitForHarvestToFinish(30000);

    serviceProviderARule.verify(moreThanOrExactly(3 + 12), getRequestedFor(urlPathEqualTo("/")));
    serviceProviderARule.verify(
        1,
        getRequestedFor(urlPathEqualTo("/"))
            .withQueryParam("report", equalTo("JR1"))
            .withQueryParam("begin", equalTo("2018-03-01"))
            .withQueryParam("end", equalTo("2018-03-31")));
    serviceProviderBRule.verify(0, getRequestedFor(urlPathEqualTo("/")));
    baseRule.verify(28, postRequestedFor(urlEqualTo(REPORTS_PATH)));
    baseRule.verify(1, putRequestedFor(urlMatching(PROVIDER_PATH + "/.*")));
  }

  @Test
  public void testNumberOfRequestsMadeForProviderConnectionError() {
    serviceProviderARule.stubFor(
        get(anyUrl()).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

    given()
        .headers(OKAPI_HEADERS)
        .get(okapiUrl + HARVESTER_START_PATH + "/dcb0eec3-f63c-440b-adcd-acca2ec44f39")
        .then()
        .statusCode(200);

    waitForHarvestToFinish();

    serviceProviderARule.verify(3, getRequestedFor(urlPathEqualTo("/")));
    serviceProviderARule.verify(
        1,
        getRequestedFor(urlPathEqualTo("/"))
            .withQueryParam("report", equalTo("JR1"))
            .withQueryParam("begin", equalTo("2018-01-01"))
            .withQueryParam("end", equalTo("2018-12-31")));
    serviceProviderBRule.verify(0, getRequestedFor(urlPathEqualTo("/")));
    baseRule.verify(28, postRequestedFor(urlEqualTo(REPORTS_PATH)));
    baseRule.verify(
        28,
        postRequestedFor(urlEqualTo(REPORTS_PATH))
            .withRequestBody(matchingJsonPath("$.report", absent()))
            .withRequestBody(matchingJsonPath("$.failedReason")));
    baseRule.verify(1, putRequestedFor(urlMatching(PROVIDER_PATH + "/.*")));
  }

  @Test
  public void testFetchListEmpty() {
    UsageDataProvider usageDataProvider = TENANT_UDP_MAP.get(TENANT_A).getFirst();
    usageDataProvider.getHarvestingConfig().setHarvestingStart("2018-01");
    usageDataProvider.getHarvestingConfig().setHarvestingEnd("2018-03");

    UUID uuid = UUID.randomUUID();
    List<CounterReport> reports =
        Stream.iterate(YearMonth.of(2018, 1), m -> m.plusMonths(1))
            .limit(3)
            .map(
                m ->
                    new CounterReport()
                        .withReport(new Report())
                        .withProviderId(uuid.toString())
                        .withYearMonth(m.toString()))
            .toList();

    baseRule.stubFor(
        get(urlPathEqualTo(REPORTS_PATH))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        Json.encodePrettily(
                            new CounterReports()
                                .withCounterReports(reports)
                                .withTotalRecords(reports.size())))));

    given()
        .headers(OKAPI_HEADERS)
        .get(okapiUrl + HARVESTER_START_PATH + "/dcb0eec3-f63c-440b-adcd-acca2ec44f39")
        .then()
        .statusCode(200);

    waitForHarvestToFinish();

    assertThat(
            LIST_APPENDER.getEvents().stream()
                .map(LogEvent::getMessage)
                .map(Message::getFormattedMessage))
        .anyMatch(msg -> msg.contains("No reports need to be downloaded"));
    serviceProviderARule.verify(0, getRequestedFor(urlPathEqualTo("/")));
    baseRule.verify(1, getRequestedFor(urlPathEqualTo(REPORTS_PATH)));
    baseRule.verify(0, postRequestedFor(urlEqualTo(REPORTS_PATH)));
    baseRule.verify(1, putRequestedFor(urlMatching(PROVIDER_PATH + "/.*")));
  }

  @Test
  public void testNumberOfRequestsMadeForProvider() {
    given()
        .headers(OKAPI_HEADERS)
        .get(okapiUrl + HARVESTER_START_PATH + "/dcb0eec3-f63c-440b-adcd-acca2ec44f39")
        .then()
        .statusCode(200);

    waitForHarvestToFinish();

    serviceProviderARule.verify(3, getRequestedFor(urlPathEqualTo("/")));
    serviceProviderARule.verify(
        1,
        getRequestedFor(urlPathEqualTo("/"))
            .withQueryParam("report", equalTo("JR1"))
            .withQueryParam("begin", equalTo("2020-01-01"))
            .withQueryParam("end", equalTo("2020-04-30")));
    serviceProviderBRule.verify(0, getRequestedFor(urlPathEqualTo("/")));
    baseRule.verify(28, postRequestedFor(urlEqualTo(REPORTS_PATH)));
    baseRule.verify(
        1,
        postRequestedFor(urlEqualTo(REPORTS_PATH))
            .withRequestBody(matchingJsonPath("$.report.month", equalTo("2020-03"))));
    baseRule.verify(1, putRequestedFor(urlMatching(PROVIDER_PATH + "/.*")));
  }

  @Test
  public void testMaxFailedAttemptsDefaultIfNothingIsStored() {
    harvestExistingMonth();

    verifyReportsQueriedWithMaxFailedAttempts(5);
  }

  @Test
  public void testMaxFailedAttemptsGlobalSetting() {
    saveErrorHandling(new ErrorHandling().withMaxFailedAttempts(7));

    harvestExistingMonth();

    verifyReportsQueriedWithMaxFailedAttempts(7);
  }

  @Test
  public void testRepeatedRunsDoNotCreateVertxInstances() {
    long vertxInstancesBefore = countVertxInstances();

    for (int i = 1; i <= 3; i++) {
      harvestWithLifecycleProvider();
    }

    assertThat(countVertxInstances()).isEqualTo(vertxInstancesBefore);
  }

  @SuppressWarnings("java:S3415") // SonarQube false positive
  @Test
  public void testRegularRunCancelsTheRetryRunInProgress() throws SchedulerException {
    WorkerVerticleITProviderGated.reset();
    // The run's downloads are deferred once the gate opens, so the stopped run has deferred items
    // and must decide against a retry
    WorkerVerticleITProviderGated.DEFER_GATED = true;
    final var usageDataProvider = TENANT_UDP_MAP.get(TENANT_A).getFirst();
    final var providerId = usageDataProvider.getId();
    usageDataProvider
        .getHarvestingConfig()
        .getSushiConfig()
        .setServiceType(WorkerVerticleITProviderGated.SERVICE_TYPE);
    final var providerJobKey = new JobKey(providerId, TENANT_A);
    final var regularTriggerKey = RetryRunTestSupport.regularTriggerKey(TENANT_A, providerId);
    // One more month than a run downloads at the same time, so the last one is still queued
    final var retryItems =
        Stream.iterate(YearMonth.of(2017, 1), month -> month.plusMonths(1))
            .limit(5)
            .map(
                month ->
                    new FetchItem(
                        "JR1", month.atDay(1).toString(), month.atEndOfMonth().toString()))
            .toList();
    final var downloadedRetryItems = retryItems.subList(0, 4);
    final var queuedRetryItem = retryItems.getLast();
    final var scheduler = StdSchedulerFactory.getDefaultScheduler();
    final var testStart = System.currentTimeMillis();

    try {
      // A retry run whose downloads are held until the gate is opened
      RetryRunTestSupport.scheduleRetryRun(scheduler, TENANT_A, providerId, retryItems);
      waitUntil(
          "the run is downloading 4 items",
          () -> WorkerVerticleITProviderGated.FETCHED.size() == 4);

      given()
          .headers(OKAPI_HEADERS)
          .get(okapiUrl + HARVESTER_START_PATH + "/" + providerId)
          .then()
          .statusCode(200);

      assertThat(scheduler.getTriggerState(regularTriggerKey))
          .as("... Quartz holds the regular run back while the retry run is in progress")
          .isEqualTo(TriggerState.BLOCKED);
      assertThat(VERTX.deploymentIDs())
          .as("... only the retry run's worker is deployed")
          .hasSize(2);
      assertThat(WorkerVerticleITProviderGated.FETCHED)
          .containsExactlyInAnyOrderElementsOf(downloadedRetryItems);
    } finally {
      WorkerVerticleITProviderGated.GATE.complete(null);
    }

    try {
      // The canceled retry run, then the regular run
      waitUntil(
          "both runs are over",
          100,
          30000,
          () -> !isJobScheduled(providerJobKey) && isHarvestFinished());

      final var fetched = WorkerVerticleITProviderGated.FETCHED;
      assertThat(fetched)
          .as("... the retry run stopped before downloading its queued item")
          .doesNotContain(queuedRetryItem);
      assertThat(fetched.subList(4, fetched.size()))
          .as("... the regular run harvested its fetch list, without the retry run's items")
          .isNotEmpty()
          .doesNotContainAnyElementsOf(retryItems);
      assertThat(scheduler.checkExists(RetryRunTestSupport.retryJobKey(TENANT_A, providerId)))
          .as("... the canceled retry run scheduled no retry, the regular run covers its items")
          .isFalse();
      assertThat(findProviderJobInfos(providerId, testStart))
          .as("... each run has its own job info, and the canceled retry run isn't a failure")
          .hasSize(2)
          .allSatisfy(jobInfo -> assertThat(jobInfo.getResult()).isEqualTo(JobInfo.Result.SUCCESS))
          .extracting(JobInfo::getId)
          .doesNotHaveDuplicates();
    } finally {
      WorkerVerticleITProviderGated.DEFER_GATED = false;
      // don't let it fire during later tests
      scheduler.deleteJob(RetryRunTestSupport.retryJobKey(TENANT_A, providerId));
    }
  }

  @Test
  public void testRetryRunEndingWhileARegularRunWaitsSchedulesNoRetry() throws SchedulerException {
    WorkerVerticleITProviderGated.reset();
    WorkerVerticleITProviderGated.DEFER_GATED = true;
    final var usageDataProvider = TENANT_UDP_MAP.get(TENANT_A).getFirst();
    final var providerId = usageDataProvider.getId();
    usageDataProvider
        .getHarvestingConfig()
        .getSushiConfig()
        .setServiceType(WorkerVerticleITProviderGated.SERVICE_TYPE);
    final var providerJobKey = new JobKey(providerId, TENANT_A);
    final var regularTriggerKey = RetryRunTestSupport.regularTriggerKey(TENANT_A, providerId);
    // As many months as a run downloads at the same time: all are downloading at once, so the
    // retry run never checks again whether to stop
    final var retryItems =
        Stream.iterate(YearMonth.of(2017, 1), month -> month.plusMonths(1))
            .limit(4)
            .map(
                month ->
                    new FetchItem(
                        "JR1", month.atDay(1).toString(), month.atEndOfMonth().toString()))
            .toList();
    final var scheduler = StdSchedulerFactory.getDefaultScheduler();

    try {
      // A retry run whose downloads are held until the gate is opened, then deferred
      RetryRunTestSupport.scheduleRetryRun(scheduler, TENANT_A, providerId, retryItems);
      waitUntil(
          "the run is downloading 4 items",
          () -> WorkerVerticleITProviderGated.FETCHED.size() == 4);

      given()
          .headers(OKAPI_HEADERS)
          .get(okapiUrl + HARVESTER_START_PATH + "/" + providerId)
          .then()
          .statusCode(200);

      assertThat(scheduler.getTriggerState(regularTriggerKey))
          .as("... Quartz holds the regular run back while the retry run is in progress")
          .isEqualTo(TriggerState.BLOCKED);
    } finally {
      WorkerVerticleITProviderGated.GATE.complete(null);
    }

    try {
      // The retry run, which ends normally with deferred items, then the regular run
      waitUntil(
          "both runs are over",
          100,
          30000,
          () -> !isJobScheduled(providerJobKey) && isHarvestFinished());

      final var fetched = WorkerVerticleITProviderGated.FETCHED;
      assertThat(fetched.subList(4, fetched.size()))
          .as("... the regular run harvested its fetch list")
          .isNotEmpty()
          .doesNotContainAnyElementsOf(retryItems);
      assertThat(scheduler.checkExists(RetryRunTestSupport.retryJobKey(TENANT_A, providerId)))
          .as("... the retry run scheduled no retry, the regular run covers its items")
          .isFalse();
    } finally {
      WorkerVerticleITProviderGated.DEFER_GATED = false;
      // don't let it fire during later tests
      scheduler.deleteJob(RetryRunTestSupport.retryJobKey(TENANT_A, providerId));
    }
  }

  @Test
  public void testRegularRunDeletesARetryJobStoredWhileItWaited() throws SchedulerException {
    WorkerVerticleITProviderGated.reset();
    final var usageDataProvider = TENANT_UDP_MAP.get(TENANT_A).getFirst();
    final var providerId = usageDataProvider.getId();
    usageDataProvider
        .getHarvestingConfig()
        .getSushiConfig()
        .setServiceType(WorkerVerticleITProviderGated.SERVICE_TYPE);
    final var providerJobKey = new JobKey(providerId, TENANT_A);
    final var regularTriggerKey = RetryRunTestSupport.regularTriggerKey(TENANT_A, providerId);
    final var retryJobKey = RetryRunTestSupport.retryJobKey(TENANT_A, providerId);
    // As many months as a run downloads at the same time: all are downloading at once, so the
    // retry run never checks again whether to stop
    final var retryItems =
        Stream.iterate(YearMonth.of(2017, 1), month -> month.plusMonths(1))
            .limit(4)
            .map(
                month ->
                    new FetchItem(
                        "JR1", month.atDay(1).toString(), month.atEndOfMonth().toString()))
            .toList();
    final var scheduler = StdSchedulerFactory.getDefaultScheduler();

    try {
      // A retry run whose downloads are held until the gate is opened
      RetryRunTestSupport.scheduleRetryRun(scheduler, TENANT_A, providerId, retryItems);
      waitUntil(
          "the run is downloading 4 items",
          () -> WorkerVerticleITProviderGated.FETCHED.size() == 4);

      given()
          .headers(OKAPI_HEADERS)
          .get(okapiUrl + HARVESTER_START_PATH + "/" + providerId)
          .then()
          .statusCode(200);
      assertThat(scheduler.getTriggerState(regularTriggerKey))
          .as("... Quartz holds the regular run back while the retry run is in progress")
          .isEqualTo(TriggerState.BLOCKED);

      // A retry run that checked for a waiting regular run just before it was scheduled stores
      // its retry job only now
      RetryRunTestSupport.scheduleRetryJob(scheduler, TENANT_A, providerId);
      assertThat(scheduler.checkExists(retryJobKey)).isTrue();
    } finally {
      WorkerVerticleITProviderGated.GATE.complete(null);
    }

    try {
      waitUntil(
          "both runs are over",
          100,
          30000,
          () -> !isJobScheduled(providerJobKey) && isHarvestFinished());

      final var fetched = WorkerVerticleITProviderGated.FETCHED;
      assertThat(fetched.subList(4, fetched.size()))
          .as("... the regular run harvested its fetch list")
          .isNotEmpty()
          .doesNotContainAnyElementsOf(retryItems);
      assertThat(scheduler.checkExists(retryJobKey))
          .as("... the regular run deleted the retry job when it started")
          .isFalse();
    } finally {
      // don't let it fire during later tests
      scheduler.deleteJob(retryJobKey);
    }
  }

  @Test
  public void testRegularRunSchedulesARetryForDeferredItems() throws SchedulerException {
    WorkerVerticleITProviderRetryLater.reset();
    final var usageDataProvider = TENANT_UDP_MAP.get(TENANT_A).getFirst();
    final var providerId = usageDataProvider.getId();
    usageDataProvider
        .getHarvestingConfig()
        .getSushiConfig()
        .setServiceType(WorkerVerticleITProviderRetryLater.SERVICE_TYPE);
    final var scheduler = StdSchedulerFactory.getDefaultScheduler();
    // The due time comes from the ClockProvider, which other ITs in this JVM may have fixed
    final var previousClock = ClockProvider.getClock();
    ClockProvider.setClock(Clock.systemUTC());
    final var testStart = Instant.now();

    try {
      given()
          .headers(OKAPI_HEADERS)
          .get(okapiUrl + HARVESTER_START_PATH + "/" + providerId)
          .then()
          .statusCode(200);
      waitUntil(
          "the regular run is over",
          () -> isHarvestFinished() && !isJobScheduled(new JobKey(providerId, TENANT_A)));

      final var deferred =
          WorkerVerticleITProviderRetryLater.FETCHED.stream()
              .filter(item -> !WorkerVerticleITProviderRetryLater.UPLOAD_BEGIN.equals(item.begin()))
              .toList();
      assertThat(deferred).as("... the provider deferred items of the fetch list").isNotEmpty();
      final var retry = RetryRunTestSupport.retryJobItems(scheduler, TENANT_A, providerId);
      assertThat(retry).as("... a retry job is stored for the deferred items").isNotNull();
      assertThat(retry.items()).containsExactlyInAnyOrderElementsOf(deferred);
      assertThat(retry.retryCount())
          .as("... with the retry count the provider gave them")
          .isEqualTo(1);
      assertThat(retry.dueAt())
          .as("... and it fires once they are due")
          .isAfterOrEqualTo(testStart.plus(WorkerVerticleITProviderRetryLater.DELAY))
          .isBefore(Instant.now().plus(WorkerVerticleITProviderRetryLater.DELAY));
    } finally {
      ClockProvider.setClock(previousClock);
      // don't let it fire during later tests
      scheduler.deleteJob(RetryRunTestSupport.retryJobKey(TENANT_A, providerId));
    }
  }

  @Test
  public void testRetryJobFiresAndTheRetryRunHarvestsTheDeferredItems() throws SchedulerException {
    WorkerVerticleITProviderRetryOnce.reset();
    final var usageDataProvider = TENANT_UDP_MAP.get(TENANT_A).getFirst();
    final var providerId = usageDataProvider.getId();
    usageDataProvider
        .getHarvestingConfig()
        .getSushiConfig()
        .setServiceType(WorkerVerticleITProviderRetryOnce.SERVICE_TYPE);
    final var providerJobKey = new JobKey(providerId, TENANT_A);
    final var retryJobKey = RetryRunTestSupport.retryJobKey(TENANT_A, providerId);
    final var scheduler = StdSchedulerFactory.getDefaultScheduler();
    // The due time comes from the ClockProvider, which other ITs in this JVM may have fixed
    final var previousClock = ClockProvider.getClock();
    ClockProvider.setClock(Clock.systemUTC());
    final var testStart = System.currentTimeMillis();

    try {
      given()
          .headers(OKAPI_HEADERS)
          .get(okapiUrl + HARVESTER_START_PATH + "/" + providerId)
          .then()
          .statusCode(200);
      waitUntil(
          "the regular run is over", () -> isHarvestFinished() && !isJobScheduled(providerJobKey));

      final var regularFetched = List.copyOf(WorkerVerticleITProviderRetryOnce.FETCHED);
      final var deferred =
          regularFetched.stream()
              .filter(
                  item ->
                      item.begin()
                          .startsWith(WorkerVerticleITProviderRetryOnce.DEFERRED_YEAR + "-"))
              .toList();
      assertThat(deferred).as("... the provider deferred items of the fetch list").isNotEmpty();
      final var retry = RetryRunTestSupport.retryJobItems(scheduler, TENANT_A, providerId);
      assertThat(retry).as("... a retry job is stored for the deferred items").isNotNull();
      assertThat(retry.items()).containsExactlyInAnyOrderElementsOf(deferred);

      // The retry job fires after the minimum retry delay and starts the retry run
      waitUntil(
          "the retry run is over",
          100,
          30000,
          () ->
              WorkerVerticleITProviderRetryOnce.FETCHED.size()
                      == regularFetched.size() + deferred.size()
                  && !isJobScheduled(retryJobKey)
                  && !isJobScheduled(providerJobKey)
                  && isHarvestFinished());

      final var fetched = WorkerVerticleITProviderRetryOnce.FETCHED;
      assertThat(fetched.subList(regularFetched.size(), fetched.size()))
          .as("... the retry run harvested only the deferred items")
          .containsExactlyInAnyOrderElementsOf(deferred);
      assertThat(scheduler.checkExists(retryJobKey))
          .as("... all items succeeded, no further retry")
          .isFalse();
      assertThat(awaitJobInfoResults(providerId, testStart))
          .as("... the regular run and the retry run each have a job info")
          .hasSize(2)
          .allSatisfy(jobInfo -> assertThat(jobInfo.getResult()).isEqualTo(JobInfo.Result.SUCCESS))
          .extracting(JobInfo::getId)
          .doesNotHaveDuplicates();
      assertThat(findProviderJobInfos(retryJobKey.getName(), testStart))
          .as("... the retry job itself has none")
          .isEmpty();
    } finally {
      ClockProvider.setClock(previousClock);
      // don't let it fire during later tests
      scheduler.deleteJob(retryJobKey);
    }
  }

  @Test
  public void testTenantHarvestRunsWhileARetryJobWaitsAndDeletesIt() throws SchedulerException {
    final var providerId = TENANT_UDP_MAP.get(TENANT_A).getFirst().getId();
    final var retryJobKey = RetryRunTestSupport.retryJobKey(TENANT_A, providerId);
    final var scheduler = StdSchedulerFactory.getDefaultScheduler();

    try {
      RetryRunTestSupport.scheduleRetryJob(scheduler, TENANT_A, providerId);

      // A waiting retry job doesn't block the tenant harvest
      given().headers(OKAPI_HEADERS).get(okapiUrl + HARVESTER_START_PATH).then().statusCode(200);
      waitForHarvestToFinish();

      serviceProviderARule.verify(3, getRequestedFor(urlPathEqualTo("/")));
      assertThat(scheduler.checkExists(retryJobKey))
          .as("... the provider's regular run deleted the retry job when it started")
          .isFalse();
    } finally {
      // don't let it fire during later tests
      scheduler.deleteJob(retryJobKey);
    }
  }

  @Test
  public void testDisablingTheTenantStopsTheRunInProgress() throws SchedulerException {
    WorkerVerticleITProviderGated.reset();
    // The run's downloads are deferred once the gate opens, so the stopped run has deferred items
    // and must decide against a retry
    WorkerVerticleITProviderGated.DEFER_GATED = true;
    final var usageDataProvider = TENANT_UDP_MAP.get(TENANT_A).getFirst();
    final var providerId = usageDataProvider.getId();
    usageDataProvider
        .getHarvestingConfig()
        .getSushiConfig()
        .setServiceType(WorkerVerticleITProviderGated.SERVICE_TYPE);
    final var providerJobKey = new JobKey(providerId, TENANT_A);
    // One more month than a run downloads at the same time, so the last one is still queued
    final var items =
        Stream.iterate(YearMonth.of(2017, 1), month -> month.plusMonths(1))
            .limit(5)
            .map(
                month ->
                    new FetchItem(
                        "JR1", month.atDay(1).toString(), month.atEndOfMonth().toString()))
            .toList();
    final var scheduler = StdSchedulerFactory.getDefaultScheduler();
    final var testStart = System.currentTimeMillis();

    try {
      // A run whose downloads are held until the gate is opened
      RetryRunTestSupport.scheduleRetryRun(scheduler, TENANT_A, providerId, items);
      waitUntil(
          "the run is downloading 4 items",
          () -> WorkerVerticleITProviderGated.FETCHED.size() == 4);

      // What disabling the tenant does with its jobs
      SchedulingUtil.deleteAllJobs(TENANT_A);

      assertThat(scheduler.checkExists(providerJobKey))
          .as("... the provider job is deleted although its run is in progress")
          .isFalse();
    } finally {
      WorkerVerticleITProviderGated.GATE.complete(null);
    }

    try {
      waitUntil("the stopped run is over", 100, 30000, HarvestingIT::isHarvestFinished);
      final var jobInfos = awaitJobInfoResults(providerId, testStart);

      assertThat(WorkerVerticleITProviderGated.FETCHED)
          .as("... the run stopped before downloading its queued item")
          .containsExactlyInAnyOrderElementsOf(items.subList(0, 4));
      assertThat(scheduler.checkExists(RetryRunTestSupport.retryJobKey(TENANT_A, providerId)))
          .as("... the stopped run scheduled no retry for its deferred items")
          .isFalse();
      assertThat(jobInfos)
          .as("... the run recorded its result, a stop isn't a failure")
          .singleElement()
          .satisfies(jobInfo -> assertThat(jobInfo.getResult()).isEqualTo(JobInfo.Result.SUCCESS));
    } finally {
      WorkerVerticleITProviderGated.DEFER_GATED = false;
      // don't let it fire during later tests
      scheduler.deleteJob(RetryRunTestSupport.retryJobKey(TENANT_A, providerId));
    }
  }

  /**
   * Polls on Awaitility's thread, not on the event loop that the database client needs.
   *
   * @return the job infos of the provider's runs since {@code sinceMillis}, once all have a result
   * @throws org.awaitility.core.ConditionTimeoutException if they don't all have a result within
   *     {@link #WAIT_TIMEOUT_MILLIS}
   */
  private static List<JobInfo> awaitJobInfoResults(String providerId, long sinceMillis) {
    return await()
        .atMost(Duration.ofMillis(WAIT_TIMEOUT_MILLIS))
        .pollInterval(Duration.ofMillis(100))
        .until(
            () -> findProviderJobInfos(providerId, sinceMillis),
            jobInfos ->
                !jobInfos.isEmpty()
                    && jobInfos.stream().allMatch(jobInfo -> jobInfo.getResult() != null));
  }

  /**
   * @return the job infos of the provider's runs scheduled since {@code sinceMillis}
   */
  private static List<JobInfo> findProviderJobInfos(String providerId, long sinceMillis) {
    return PostgresClient.getInstance(VERTX, TENANT_A)
        .get(
            TABLE_NAME_JOBS,
            JobInfo.class,
            new Criterion(
                new Criteria().addField("'providerId'").setOperation("=").setVal(providerId)),
            false)
        .toCompletionStage()
        .toCompletableFuture()
        .join()
        .getResults()
        .stream()
        .filter(jobInfo -> jobInfo.getTimestamp() >= sinceMillis)
        .toList();
  }

  /** Each Vertx instance runs exactly one blocked-thread-checker thread. */
  private static long countVertxInstances() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(Thread::isAlive)
        .filter(t -> t.getName().startsWith("vertx-blocked-thread-checker"))
        .count();
  }

  /** Harvests provider A with {@link WorkerVerticleITProviderLifecycle} and waits for the end. */
  private void harvestWithLifecycleProvider() {
    WorkerVerticleITProviderLifecycle.reset();
    var usageDataProvider = TENANT_UDP_MAP.get(TENANT_A).getFirst();
    var providerId = usageDataProvider.getId();
    usageDataProvider
        .getHarvestingConfig()
        .getSushiConfig()
        .setServiceType(WorkerVerticleITProviderLifecycle.SERVICE_TYPE);

    given()
        .headers(OKAPI_HEADERS)
        .get(okapiUrl + HARVESTER_START_PATH + "/dcb0eec3-f63c-440b-adcd-acca2ec44f39")
        .then()
        .statusCode(200);

    waitUntil(
        "the run is over and its endpoint closed",
        () ->
            WorkerVerticleITProviderLifecycle.CLOSED.get() > 0
                && isHarvestFinished()
                && !isJobScheduled(new JobKey(providerId, TENANT_A)));
  }

  private static boolean isJobScheduled(JobKey jobKey) {
    try {
      return StdSchedulerFactory.getDefaultScheduler().checkExists(jobKey);
    } catch (SchedulerException e) {
      return false;
    }
  }

  private static void verifyReportsQueriedWithMaxFailedAttempts(int expected) {
    baseRule.verify(
        1,
        getRequestedFor(urlPathEqualTo(REPORTS_PATH))
            .withQueryParam("query", containing("failedAttempts>=" + expected + ")")));
  }

  /** Harvests one month that already exists, so the worker has nothing to fetch and ends soon. */
  private void harvestExistingMonth() {
    String month = "2018-01";
    HarvestingConfig harvestingConfig =
        TENANT_UDP_MAP.get(TENANT_A).getFirst().getHarvestingConfig();
    harvestingConfig.setHarvestingStart(month);
    harvestingConfig.setHarvestingEnd(month);
    baseRule.stubFor(
        get(urlPathEqualTo(REPORTS_PATH))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        Json.encodePrettily(
                            new CounterReports()
                                .withCounterReports(
                                    List.of(new CounterReport().withYearMonth(month)))
                                .withTotalRecords(1)))));

    given()
        .headers(OKAPI_HEADERS)
        .get(okapiUrl + HARVESTER_START_PATH + "/dcb0eec3-f63c-440b-adcd-acca2ec44f39")
        .then()
        .statusCode(200);

    waitUntil(
        "the existing month was queried and the run is over",
        () ->
            !baseRule.findAll(getRequestedFor(urlPathEqualTo(REPORTS_PATH))).isEmpty()
                && isHarvestFinished());
  }

  private static void waitForHarvestToFinish() {
    waitForHarvestToFinish(WAIT_TIMEOUT_MILLIS);
  }

  /**
   * Checks only once a second: /start answers before the worker is deployed, so an earlier check
   * could find no worker yet and treat a harvest that has not started as finished.
   */
  private static void waitForHarvestToFinish(long timeoutMillis) {
    waitUntil("the harvest is over", 1000, timeoutMillis, HarvestingIT::isHarvestFinished);
  }

  private static void waitForLeftoverHarvest() {
    if (!isHarvestFinished()) {
      waitUntil("the leftover harvest is over", HarvestingIT::isHarvestFinished);
    }
  }

  private static boolean isHarvestFinished() {
    return VERTX.deploymentIDs().size() <= 1;
  }

  private static void waitUntil(String description, BooleanSupplier condition) {
    waitUntil(description, 100, WAIT_TIMEOUT_MILLIS, condition);
  }

  /**
   * Polls on Awaitility's thread, so the condition may block. The first check is after one
   * interval.
   *
   * @param description what is waited for, named in the timeout failure
   */
  private static void waitUntil(
      String description, long intervalMillis, long timeoutMillis, BooleanSupplier condition) {
    await(description)
        .pollDelay(Duration.ofMillis(intervalMillis))
        .pollInterval(Duration.ofMillis(intervalMillis))
        .atMost(Duration.ofMillis(timeoutMillis))
        .until(condition::getAsBoolean);
  }

  private static void undeployHarvestWorkers(TestContext context) {
    VERTX.deploymentIDs().stream()
        .filter(id -> !id.equals(restVerticleId))
        .forEach(
            id ->
                (VERTX.deploymentIDs().contains(id) ? VERTX.undeploy(id) : Future.succeededFuture())
                    .onComplete(context.asyncAssertSuccess()));
  }

  private static void saveErrorHandling(ErrorHandling errorHandling) {
    ErrorHandlingPgUtil.upsert(VERTX.getOrCreateContext(), TENANT_A, errorHandling)
        .toCompletionStage()
        .toCompletableFuture()
        .join();
  }

  private static void deleteErrorHandling() {
    PostgresClient.getInstance(VERTX, TENANT_A)
        .delete(ERROR_HANDLING_TABLE, new Criterion(new Criteria()))
        .toCompletionStage()
        .toCompletableFuture()
        .join();
  }

  static class UDPResponseTransformer extends ResponseDefinitionTransformer {

    @Override
    public ResponseDefinition transform(
        Request request,
        ResponseDefinition responseDefinition,
        FileSource files,
        Parameters parameters) {

      String tenant = request.getHeader(XOkapiHeaders.TENANT);
      Matcher matcher = PROVIDER_PATH_WITH_ID_PATTERN.matcher(request.getUrl());
      String uuid = (matcher.matches()) ? matcher.group(1) : "";

      return Optional.ofNullable(TENANT_UDP_MAP.get(tenant))
          .flatMap(
              list ->
                  list.stream()
                      .filter(udp -> udp.getId().equals(uuid))
                      .findFirst()
                      .map(Json::encodePrettily))
          .map(s -> new ResponseDefinitionBuilder().withStatus(200).withBody(s).build())
          .orElse(new ResponseDefinitionBuilder().withStatus(404).build());
    }

    @Override
    public boolean applyGlobally() {
      return false;
    }

    @Override
    public String getName() {
      return "UDPResponseTransformer";
    }
  }
}
