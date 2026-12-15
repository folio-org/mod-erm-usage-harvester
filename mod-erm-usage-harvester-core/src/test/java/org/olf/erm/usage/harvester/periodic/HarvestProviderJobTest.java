package org.olf.erm.usage.harvester.periodic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.Json;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.folio.rest.jaxrs.model.ErrorHandling;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.olf.erm.usage.harvester.ClockProvider;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.endpoints.WorkerVerticleITProviderCounter1011;
import org.olf.erm.usage.harvester.endpoints.WorkerVerticleITProviderGated;
import org.olf.erm.usage.harvester.endpoints.WorkerVerticleITProviderLifecycle;
import org.olf.erm.usage.harvester.endpoints.WorkerVerticleITProviderRetryLater;
import org.olf.erm.usage.harvester.worker.FetchItemBatch;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;

/**
 * Test class for {@link HarvestProviderJob}. Runs the job on the test thread against a {@link
 * FakeOkapi} and an unstarted scheduler, so the tests see what the job decides once a run is over,
 * without Quartz firing anything.
 */
class HarvestProviderJobTest {

  private static final String TENANT = "tenant";
  private static final String PROVIDER_ID = "a1b2c3d4-0000-4000-8000-000000000001";
  private static final Duration DEFAULT_1011_WAIT = Duration.ofMinutes(30);
  private static final String SETTINGS_FAILURE = "error handling settings unavailable";

  private static final List<FetchItem> FETCH_LIST =
      List.of(
          new FetchItem("TR", "2024-01-01", "2024-01-31"),
          new FetchItem("TR", "2024-02-01", "2024-02-29"));

  private static final List<FetchItem> GATED_ITEMS =
      Stream.iterate(YearMonth.of(2017, 1), month -> month.plusMonths(1))
          .limit(5)
          .map(
              month ->
                  new FetchItem("TR", month.atDay(1).toString(), month.atEndOfMonth().toString()))
          .toList();

  private Vertx vertx;
  private Scheduler scheduler;
  private Clock previousClock;

  @BeforeEach
  void setUp() throws SchedulerException {
    vertx = Vertx.vertx();
    scheduler = TestSchedulers.newUnstartedScheduler();

    previousClock = ClockProvider.getClock();
    ClockProvider.setClock(Clock.systemUTC());

    WorkerVerticleITProviderLifecycle.reset();
    WorkerVerticleITProviderRetryLater.reset();
    WorkerVerticleITProviderCounter1011.reset();
    WorkerVerticleITProviderGated.reset();
  }

  @AfterEach
  void tearDown() throws SchedulerException {
    WorkerVerticleITProviderGated.reset();
    ClockProvider.setClock(previousClock);
    scheduler.shutdown();
    vertx.close().await();
  }

  @Test
  void testRegularRunHarvestsTheFetchListAndDeletesAWaitingRetryJob() throws Exception {
    final var okapi = startOkapi(WorkerVerticleITProviderLifecycle.SERVICE_TYPE, "active");
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER_ID);
    RetryRunTestSupport.scheduleRetryJob(scheduler, TENANT, PROVIDER_ID);

    regularJob().execute(context());

    assertThat(WorkerVerticleITProviderLifecycle.FETCHED)
        .as("... the run harvested its fetch list")
        .containsExactlyInAnyOrderElementsOf(FETCH_LIST);
    assertThat(okapi.requests())
        .as("... and updated the provider's harvesting date")
        .contains("PUT /usage-data-providers/" + PROVIDER_ID);
    assertThat(retryJob()).as("... the waiting retry job is deleted").isNull();
    assertUndeployed(WorkerVerticleITProviderLifecycle.CLOSED.get());
  }

  @Test
  void testRegularRunSchedulesARetryForDeferredItems() throws Exception {
    startOkapi(WorkerVerticleITProviderRetryLater.SERVICE_TYPE, "active");
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER_ID);
    final var testStart = Instant.now();

    regularJob().execute(context());

    assertRetryJob(
        FETCH_LIST, 1, testStart, WorkerVerticleITProviderRetryLater.DELAY, "the provider's");
    assertUndeployed(WorkerVerticleITProviderRetryLater.CLOSED.get());
  }

  @Test
  void testRetryRunSchedulesTheNextRetryWithAnIncreasedRetryCount() throws Exception {
    startOkapi(WorkerVerticleITProviderRetryLater.SERVICE_TYPE, "active");
    final var job = retryJob(FETCH_LIST, 2);
    final var testStart = Instant.now();

    job.execute(context());

    assertThat(WorkerVerticleITProviderRetryLater.FETCHED)
        .as("... the retry run harvested its retry items")
        .containsExactlyInAnyOrderElementsOf(FETCH_LIST);
    assertRetryJob(
        FETCH_LIST, 3, testStart, WorkerVerticleITProviderRetryLater.DELAY, "the provider's");
  }

  @Test
  void testDefaultStrategyDefersAnItemOnCounter1011() throws Exception {
    startOkapi(WorkerVerticleITProviderCounter1011.SERVICE_TYPE, "active");
    final var items = FETCH_LIST.subList(0, 1);
    final var job = retryJob(items, 0);
    final var testStart = Instant.now();

    job.execute(context());

    assertRetryJob(items, 1, testStart, DEFAULT_1011_WAIT, "the default 1011");
    assertUndeployed(WorkerVerticleITProviderCounter1011.CLOSED.get());
  }

  @Test
  void testAbortedRunStillSchedulesTheItemsItDeferredAndClosesTheEndpoint() throws Exception {
    final var okapi = startOkapi(WorkerVerticleITProviderRetryLater.SERVICE_TYPE, "active");
    okapi.failCounterReports();
    // the first two are deferred, the third returns reports whose uploads all fail
    final var deferred =
        List.of(
            new FetchItem("TR", "2025-01-01", "2025-01-31"),
            new FetchItem("TR", "2025-02-01", "2025-02-28"));
    final var items =
        Stream.concat(
                deferred.stream(),
                Stream.of(
                    new FetchItem(
                        "TR", WorkerVerticleITProviderRetryLater.UPLOAD_BEGIN, "2025-03-31")))
            .toList();
    final var job = retryJob(items, 0);
    final var testStart = Instant.now();

    assertThatThrownBy(() -> job.execute(context()))
        .as("... the aborted run fails the job")
        .isInstanceOf(JobExecutionException.class);

    assertRetryJob(
        deferred, 1, testStart, WorkerVerticleITProviderRetryLater.DELAY, "the provider's");
    assertUndeployed(WorkerVerticleITProviderRetryLater.CLOSED.get());
  }

  @Test
  void testDisablingTheTenantStopsTheRunWithoutARetry() throws Exception {
    startOkapi(WorkerVerticleITProviderGated.SERVICE_TYPE, "active");
    WorkerVerticleITProviderGated.DEFER_GATED = true;
    final var job = retryJob(GATED_ITEMS, 0);

    // what disabling the tenant does with its jobs, while 4 items are downloading
    runWhileDownloading(job, () -> SchedulingUtil.deleteAllJobs(scheduler, TENANT));

    assertStoppedBeforeTheQueuedItem();
    assertThat(retryJob())
        .as("... the stopped run scheduled no retry for its deferred items")
        .isNull();
  }

  @Test
  void testWaitingRegularRunStopsTheRetryRunWithoutARetry() throws Exception {
    startOkapi(WorkerVerticleITProviderGated.SERVICE_TYPE, "active");
    WorkerVerticleITProviderGated.DEFER_GATED = true;
    final var job = retryJob(GATED_ITEMS, 0);

    runWhileDownloading(job, this::scheduleRegularRun);

    assertStoppedBeforeTheQueuedItem();
    assertThat(retryJob())
        .as("... the stopped run scheduled no retry for its deferred items")
        .isNull();
  }

  @SuppressWarnings("java:S3415") // SonarCube false positive
  @Test
  void testRetryRunEndingWhileARegularRunWaitsSchedulesNoRetry() throws Exception {
    startOkapi(WorkerVerticleITProviderGated.SERVICE_TYPE, "active");
    WorkerVerticleITProviderGated.DEFER_GATED = true;
    // as many items as a run downloads at the same time: the run never checks again whether to
    // stop, it ends normally with all of them deferred
    final var items = GATED_ITEMS.subList(0, 4);
    final var job = retryJob(items, 0);

    runWhileDownloading(job, this::scheduleRegularRun);

    assertThat(WorkerVerticleITProviderGated.FETCHED).containsExactlyInAnyOrderElementsOf(items);
    assertThat(retryJob())
        .as("... no retry, the waiting regular run covers the deferred items")
        .isNull();
  }

  @Test
  void testInactiveProviderFailsTheJobBeforeDeploying() throws SchedulerException {
    startOkapi(WorkerVerticleITProviderLifecycle.SERVICE_TYPE, "inactive");
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER_ID);
    final var job = regularJob();

    assertThatThrownBy(() -> job.execute(context()))
        .as("... the job fails, naming the cause")
        .isInstanceOf(JobExecutionException.class)
        .hasMessageContaining("HarvestingStatus not ACTIVE");
    assertThat(WorkerVerticleITProviderLifecycle.CREATED)
        .as("... no endpoint was created")
        .hasValue(0);
    assertThat(vertx.deploymentIDs()).as("... no worker was deployed").isEmpty();
  }

  @Test
  void testRegularRunFailsBeforeDeployingWhenTheSettingsFailToLoad() {
    startOkapi(WorkerVerticleITProviderLifecycle.SERVICE_TYPE, "active");
    final var job = jobWithFailingSettings();

    assertFailsBeforeDeploying(job);
  }

  @Test
  void testRetryRunFailsBeforeDeployingWhenTheSettingsFailToLoad() {
    startOkapi(WorkerVerticleITProviderLifecycle.SERVICE_TYPE, "active");
    final var job = jobWithFailingSettings();
    job.setRetryItems(RetryItemsCodec.encode(FETCH_LIST));
    job.setRetryCount(1);

    assertFailsBeforeDeploying(job);
  }

  private void assertFailsBeforeDeploying(final HarvestProviderJob job) {
    assertThatThrownBy(() -> job.execute(context()))
        .as("... the job fails, naming the cause")
        .isInstanceOf(JobExecutionException.class)
        .hasRootCauseMessage(SETTINGS_FAILURE);
    assertThat(WorkerVerticleITProviderLifecycle.CREATED)
        .as("... no endpoint was created")
        .hasValue(0);
    assertThat(vertx.deploymentIDs()).as("... no worker was deployed").isEmpty();
  }

  private void assertRetryJob(
      final List<FetchItem> items,
      final int retryCount,
      final Instant testStart,
      final Duration wait,
      final String waitName)
      throws SchedulerException {
    final var retry = retryJob();
    assertThat(retry).as("... a retry job is stored for the deferred items").isNotNull();
    assertThat(retry.items()).containsExactlyInAnyOrderElementsOf(items);
    assertThat(retry.retryCount()).as("... with retry count %d", retryCount).isEqualTo(retryCount);
    assertThat(retry.dueAt())
        .as("... due after %s wait", waitName)
        .isAfterOrEqualTo(testStart.plus(wait))
        .isBefore(Instant.now().plus(wait));
  }

  private void assertUndeployed(final int closedEndpoints) {
    assertThat(vertx.deploymentIDs()).as("... the worker is undeployed").isEmpty();
    assertThat(closedEndpoints).as("... which closed its endpoint").isEqualTo(1);
  }

  private static void assertStoppedBeforeTheQueuedItem() {
    assertThat(WorkerVerticleITProviderGated.FETCHED)
        .as("... the run stopped before downloading its queued item")
        .containsExactlyInAnyOrderElementsOf(GATED_ITEMS.subList(0, 4));
  }

  /**
   * Runs the job on another thread, waits until it is downloading 4 items, then does {@code
   * meanwhile}, releases the downloads and waits for the job to end.
   */
  private void runWhileDownloading(final HarvestProviderJob job, final SchedulerAction meanwhile)
      throws Exception {
    final var context = context();
    final var run =
        CompletableFuture.runAsync(
            () -> {
              try {
                job.execute(context);
              } catch (JobExecutionException e) {
                throw new CompletionException(e);
              }
            });
    try {
      await()
          .atMost(Duration.ofSeconds(10))
          .until(() -> WorkerVerticleITProviderGated.FETCHED.size() == 4);
      meanwhile.run();
    } finally {
      WorkerVerticleITProviderGated.GATE.complete(null);
    }
    run.get(10, TimeUnit.SECONDS);
  }

  @FunctionalInterface
  private interface SchedulerAction {
    void run() throws SchedulerException;
  }

  /** What starting a regular run of the provider does while its retry run is in progress */
  private void scheduleRegularRun() throws SchedulerException {
    SchedulingUtil.scheduleProviderJob(scheduler, TENANT, PROVIDER_ID);
  }

  private FetchItemBatch retryJob() throws SchedulerException {
    return RetryRunTestSupport.retryJobItems(scheduler, TENANT, PROVIDER_ID);
  }

  private FakeOkapi startOkapi(final String serviceType, final String harvestingStatus) {
    final var okapi = FakeOkapi.start(vertx, provider(serviceType, harvestingStatus));
    final Context vertxContext = vertx.getOrCreateContext();
    vertxContext.config().put("okapiUrl", okapi.url());
    try {
      scheduler.getContext().put("vertxContext", vertxContext);
    } catch (SchedulerException e) {
      throw new IllegalStateException(e);
    }
    return okapi;
  }

  private static UsageDataProvider provider(
      final String serviceType, final String harvestingStatus) {
    return Json.decodeValue(
        """
        {
          "id": "%s",
          "label": "Provider",
          "harvestingConfig": {
            "harvestingStatus": "%s",
            "sushiConfig": { "serviceType": "%s", "serviceUrl": "http://localhost" },
            "reportRelease": "5",
            "requestedReports": ["TR"],
            "harvestingStart": "2024-01",
            "harvestingEnd": "2024-02"
          }
        }
        """
            .formatted(PROVIDER_ID, harvestingStatus, serviceType),
        UsageDataProvider.class);
  }

  /** A regular run, whose error handling settings come from the defaults, as if none are stored */
  private static HarvestProviderJob regularJob() {
    final var job =
        new HarvestProviderJob() {
          @Override
          Future<ErrorHandling> loadErrorHandling(
              final Context vertxContext, final String tenantId) {
            return Future.succeededFuture(new ErrorHandling());
          }
        };
    job.setTenantId(TENANT);
    job.setProviderId(PROVIDER_ID);
    return job;
  }

  /** A retry run of the items, with the provider job stored as {@link HarvestRetryJob} stores it */
  private HarvestProviderJob retryJob(final List<FetchItem> items, final int retryCount)
      throws SchedulerException {
    SchedulingUtil.scheduleRetryRun(
        scheduler, TENANT, PROVIDER_ID, FetchItemBatch.of(items, retryCount));
    final var job = regularJob();
    job.setRetryItems(RetryItemsCodec.encode(items));
    job.setRetryCount(retryCount);
    return job;
  }

  private static HarvestProviderJob jobWithFailingSettings() {
    final var job =
        new HarvestProviderJob() {
          @Override
          Future<ErrorHandling> loadErrorHandling(
              final Context vertxContext, final String tenantId) {
            return Future.failedFuture(new IllegalStateException(SETTINGS_FAILURE));
          }
        };
    job.setTenantId(TENANT);
    job.setProviderId(PROVIDER_ID);
    return job;
  }

  /** The job only reads the scheduler, so a proxy answering just that is enough. */
  private JobExecutionContext context() {
    return (JobExecutionContext)
        Proxy.newProxyInstance(
            JobExecutionContext.class.getClassLoader(),
            new Class<?>[] {JobExecutionContext.class},
            (proxy, method, args) -> {
              if (method.getName().equals("getScheduler")) {
                return scheduler;
              }
              throw new UnsupportedOperationException(method.getName());
            });
  }
}
