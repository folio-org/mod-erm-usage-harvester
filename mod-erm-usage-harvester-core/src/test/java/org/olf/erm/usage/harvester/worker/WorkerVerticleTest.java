package org.olf.erm.usage.harvester.worker;

import static io.vertx.core.ThreadingModel.WORKER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.olf.erm.usage.harvester.worker.WorkerVerticle.ErrorHandlingLoader;

import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.ext.web.client.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.folio.rest.jaxrs.model.CounterReport;
import org.folio.rest.jaxrs.model.ErrorHandling;
import org.folio.rest.jaxrs.model.HarvestingConfig;
import org.folio.rest.jaxrs.model.SushiConfig;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.folio.rest.jaxrs.model.UsageDataProviders;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.olf.erm.usage.harvester.ClockProvider;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.client.ExtCounterReportsClient;
import org.olf.erm.usage.harvester.client.ExtUsageDataProvidersClient;
import org.olf.erm.usage.harvester.endpoints.WorkerVerticleITProviderAbort;
import org.olf.erm.usage.harvester.endpoints.WorkerVerticleITProviderLifecycle;
import org.olf.erm.usage.harvester.endpoints.WorkerVerticleITProviderRetryLater;
import org.olf.erm.usage.harvester.errorhandling.ErrorHandlingDefaults;

/** Test class for {@link WorkerVerticle} */
class WorkerVerticleTest {

  private static final String START_FAILURE = "start failed after endpoint creation";
  private static final String FETCH_LIST_FAILURE = "fetch list failed";
  private static final String ERROR_HANDLING_FAILURE = "error handling failed";
  private static final int MAX_FAILED_ATTEMPTS = 7;
  private static final Instant DUE_AT = Instant.parse("2025-02-01T10:30:00Z");

  private Vertx vertx;
  private UsageDataProvider usageDataProvider;

  @BeforeEach
  void setUp() {
    vertx = Vertx.vertx();
    WorkerVerticleITProviderLifecycle.reset();
    WorkerVerticleITProviderAbort.reset();
    WorkerVerticleITProviderRetryLater.reset();
    usageDataProvider =
        new UsageDataProvider()
            .withId("a1b2c3d4-0000-4000-8000-000000000001")
            .withLabel("Provider")
            .withHarvestingConfig(
                new HarvestingConfig()
                    .withSushiConfig(
                        new SushiConfig()
                            .withServiceType(WorkerVerticleITProviderLifecycle.SERVICE_TYPE)));
  }

  @AfterEach
  void tearDown() {
    vertx.close().await();
  }

  @SuppressWarnings("squid:S3415") // Order of 'assertThat(...)' arguments
  @Test
  void testSuccessfulStartClosesEndpointWhenRunIsOver() {
    final var usageDataProvidersClient = new UsageDataProvidersClientStub(false);
    final var counterReportsClient =
        new CounterReportsClientStub(Future.succeededFuture(List.of()));
    final var workerVerticle =
        new WorkerVerticle(
            counterReportsClient,
            usageDataProvidersClient,
            "tenant",
            usageDataProvider,
            1,
            loadErrorHandling(
                Future.succeededFuture(
                    new ErrorHandling().withMaxFailedAttempts(MAX_FAILED_ATTEMPTS))),
            FetchItemBatch.EMPTY,
            Optional::empty);

    final var run = runToEnd(workerVerticle);
    run.finished().await();
    final var deploymentId = run.deploymentId();

    assertThat(usageDataProvidersClient.harvestingDateUpdates.get()).isEqualTo(1);
    assertThat(counterReportsClient.requestedMaxFailedAttempts.get())
        .isEqualTo(MAX_FAILED_ATTEMPTS);
    assertThat(WorkerVerticleITProviderLifecycle.CREATED.get()).isEqualTo(1);
    assertThat(WorkerVerticleITProviderLifecycle.CREATED_IN_DEPLOYMENTS)
        .containsExactly(deploymentId);
    assertThat(WorkerVerticleITProviderLifecycle.CREATED_WITH_VERTX).containsExactly(vertx);
    assertThat(WorkerVerticleITProviderLifecycle.CLOSED.get()).isEqualTo(1);
    assertThat(counterReportsClient.fetchListRequests.get())
        .as("... the fetch list was loaded once")
        .isEqualTo(1);
    assertThat(workerVerticle.deferredItems().items()).as("... nothing to retry").isEmpty();
  }

  @Test
  void testRunEndingInsideStartIsUndeployedByTheDeployer() {
    // with an empty fetch list and only completed futures, the run is over inside start()
    final var workerVerticle =
        new WorkerVerticle(
            new CounterReportsClientStub(Future.succeededFuture(List.of())),
            new UsageDataProvidersClientStub(false),
            "tenant",
            usageDataProvider,
            1,
            loadErrorHandling(Future.succeededFuture(new ErrorHandling())),
            FetchItemBatch.EMPTY,
            Optional::empty);

    final String deploymentId = deploy(workerVerticle).await();
    workerVerticle.getFinished().await();
    assertThat(vertx.deploymentIDs())
        .as("... the verticle doesn't undeploy itself")
        .contains(deploymentId);
    assertThat(WorkerVerticleITProviderLifecycle.CLOSED.get())
        .as("... so its endpoint is still open")
        .isZero();

    vertx.undeploy(deploymentId).await();
    assertThat(vertx.deploymentIDs())
        .as("... the deployer undeploys it")
        .doesNotContain(deploymentId);
    assertThat(WorkerVerticleITProviderLifecycle.CLOSED.get())
        .as("... which closes the endpoint")
        .isEqualTo(1);
  }

  @Test
  void testEndpointClosedWhenFetchListFails() {
    final var workerVerticle =
        new WorkerVerticle(
            new CounterReportsClientStub(
                Future.failedFuture(new IllegalStateException(FETCH_LIST_FAILURE))),
            new UsageDataProvidersClientStub(false),
            "tenant",
            usageDataProvider,
            1,
            loadErrorHandling(Future.succeededFuture(new ErrorHandling())),
            FetchItemBatch.EMPTY,
            Optional::empty);

    assertThatThrownBy(runToEnd(workerVerticle).finished()::await).hasMessage(FETCH_LIST_FAILURE);

    assertThat(WorkerVerticleITProviderLifecycle.CREATED.get()).isEqualTo(1);
    assertThat(WorkerVerticleITProviderLifecycle.CLOSED.get()).isEqualTo(1);
  }

  @Test
  void testRunAbortedIfErrorHandlingCannotBeLoaded() {
    final var counterReportsClient =
        new CounterReportsClientStub(Future.succeededFuture(List.of()));
    final var workerVerticle =
        new WorkerVerticle(
            counterReportsClient,
            new UsageDataProvidersClientStub(false),
            "tenant",
            usageDataProvider,
            1,
            loadErrorHandling(
                Future.failedFuture(new IllegalStateException(ERROR_HANDLING_FAILURE))),
            FetchItemBatch.EMPTY,
            Optional::empty);

    assertThatThrownBy(runToEnd(workerVerticle).finished()::await)
        .hasMessage(ERROR_HANDLING_FAILURE);

    assertThat(counterReportsClient.fetchListRequests.get()).isZero();
    assertThat(WorkerVerticleITProviderLifecycle.CLOSED.get()).isEqualTo(1);
  }

  @Test
  void testMaxFailedAttemptsDefaultIfOptionIsNotSet() {
    final var counterReportsClient =
        new CounterReportsClientStub(Future.succeededFuture(List.of()));
    final var workerVerticle =
        new WorkerVerticle(
            counterReportsClient,
            new UsageDataProvidersClientStub(false),
            "tenant",
            usageDataProvider,
            1,
            loadErrorHandling(Future.succeededFuture(new ErrorHandling())),
            FetchItemBatch.EMPTY,
            Optional::empty);

    runToEnd(workerVerticle).finished().await();

    assertThat(counterReportsClient.requestedMaxFailedAttempts.get())
        .isEqualTo(ErrorHandlingDefaults.MAX_FAILED_ATTEMPTS);
  }

  @Test
  void testDownloadsCutOffByAbortAreNotUploaded() {
    usageDataProvider
        .getHarvestingConfig()
        .getSushiConfig()
        .setServiceType(WorkerVerticleITProviderAbort.SERVICE_TYPE);
    // the first download is still running when the second one's 5 failed uploads abort the run
    final var counterReportsClient =
        new CounterReportsClientStub(
            Future.succeededFuture(
                List.of(
                    new FetchItem("TR", WorkerVerticleITProviderAbort.PENDING_BEGIN, "2025-01-31"),
                    new FetchItem("TR", "2025-02-01", "2025-02-28"))));
    final var workerVerticle =
        new WorkerVerticle(
            counterReportsClient,
            new UsageDataProvidersClientStub(false),
            "tenant",
            usageDataProvider,
            2,
            loadErrorHandling(Future.succeededFuture(new ErrorHandling())),
            FetchItemBatch.EMPTY,
            Optional::empty);

    assertThatThrownBy(runToEnd(workerVerticle).finished()::await)
        .hasMessage("Stopping after 5 failed uploads in a row");

    assertThat(WorkerVerticleITProviderAbort.CLOSED.get()).isEqualTo(1);
    assertThat(counterReportsClient.uploads.get())
        .as(
            "... only the reports that caused the abort were uploaded, nothing of the cut-off"
                + " download")
        .isEqualTo(WorkerVerticleITProviderAbort.REPORTS_PER_FETCH);
  }

  @Test
  void testStartsWithFetchItemBatchInsteadOfFetchList() {
    final var initialItems =
        List.of(
            new FetchItem("TR", "2025-01-01", "2025-01-31"),
            new FetchItem("DR", "2025-02-01", "2025-02-28"));
    final var usageDataProvidersClient = new UsageDataProvidersClientStub(false);
    final var counterReportsClient =
        new CounterReportsClientStub(
            Future.succeededFuture(List.of(new FetchItem("PR", "2024-01-01", "2024-01-31"))));
    final var errorHandlingLoads = new AtomicInteger();
    final var workerVerticle =
        new WorkerVerticle(
            counterReportsClient,
            usageDataProvidersClient,
            "tenant",
            usageDataProvider,
            1,
            context -> {
              errorHandlingLoads.incrementAndGet();
              return Future.succeededFuture(new ErrorHandling());
            },
            new FetchItemBatch(initialItems, 2, DUE_AT),
            Optional::empty);

    runToEnd(workerVerticle).finished().await();

    assertThat(WorkerVerticleITProviderLifecycle.FETCHED)
        .as("... exactly the initial items were fetched")
        .containsExactlyInAnyOrderElementsOf(initialItems);
    assertThat(counterReportsClient.fetchListRequests.get())
        .as("... the fetch list was not loaded")
        .isZero();
    assertThat(errorHandlingLoads.get())
        .as("... the error handling settings are only needed for the fetch list")
        .isZero();
    assertThat(usageDataProvidersClient.harvestingDateUpdates.get())
        .as("... a retry run doesn't update the last harvesting date")
        .isZero();
    assertThat(WorkerVerticleITProviderLifecycle.CLOSED.get()).isEqualTo(1);
    assertThat(workerVerticle.deferredItems().items()).as("... nothing to retry").isEmpty();
  }

  @Test
  void testEmptyFetchItemBatchStartsWithFetchList() {
    final var fetchList = List.of(new FetchItem("PR", "2024-01-01", "2024-01-31"));
    final var usageDataProvidersClient = new UsageDataProvidersClientStub(false);
    final var counterReportsClient =
        new CounterReportsClientStub(Future.succeededFuture(fetchList));
    final var workerVerticle =
        new WorkerVerticle(
            counterReportsClient,
            usageDataProvidersClient,
            "tenant",
            usageDataProvider,
            1,
            loadErrorHandling(
                Future.succeededFuture(
                    new ErrorHandling().withMaxFailedAttempts(MAX_FAILED_ATTEMPTS))),
            FetchItemBatch.EMPTY,
            Optional::empty);

    runToEnd(workerVerticle).finished().await();

    assertThat(counterReportsClient.fetchListRequests.get())
        .as("... the fetch list was loaded once")
        .isEqualTo(1);
    assertThat(counterReportsClient.requestedMaxFailedAttempts.get())
        .isEqualTo(MAX_FAILED_ATTEMPTS);
    assertThat(WorkerVerticleITProviderLifecycle.FETCHED)
        .as("... the items of the fetch list were fetched")
        .containsExactlyElementsOf(fetchList);
    assertThat(usageDataProvidersClient.harvestingDateUpdates.get())
        .as("... a regular run updates the last harvesting date")
        .isEqualTo(1);
    assertThat(WorkerVerticleITProviderLifecycle.CLOSED.get()).isEqualTo(1);
  }

  @Test
  void testRunWithFetchItemBatchDoesNotNeedErrorHandling() {
    final var item = new FetchItem("TR", "2025-01-01", "2025-01-31");
    final var workerVerticle =
        new WorkerVerticle(
            new CounterReportsClientStub(Future.succeededFuture(List.of())),
            new UsageDataProvidersClientStub(false),
            "tenant",
            usageDataProvider,
            1,
            loadErrorHandling(
                Future.failedFuture(new IllegalStateException(ERROR_HANDLING_FAILURE))),
            new FetchItemBatch(List.of(item), 0, DUE_AT),
            Optional::empty);

    runToEnd(workerVerticle).finished().await();

    assertThat(WorkerVerticleITProviderLifecycle.FETCHED)
        .as("... the item was fetched although the error handling settings can't be loaded")
        .containsExactly(item);
    assertThat(WorkerVerticleITProviderLifecycle.CLOSED.get()).isEqualTo(1);
  }

  @Test
  void testFetchItemBatchMustNotBeNull() {
    final var counterReportsClient =
        new CounterReportsClientStub(Future.succeededFuture(List.of()));
    final var usageDataProvidersClient = new UsageDataProvidersClientStub(false);
    final var errorHandlingLoader = loadErrorHandling(Future.succeededFuture(new ErrorHandling()));

    assertThatThrownBy(
            () ->
                new WorkerVerticle(
                    counterReportsClient,
                    usageDataProvidersClient,
                    "tenant",
                    usageDataProvider,
                    1,
                    errorHandlingLoader,
                    null,
                    Optional::empty))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void testDeferredItemsWhenNeverStarted() {
    final var workerVerticle = createNeverStartedVerticle();

    assertThat(workerVerticle.deferredItems())
        .as("... a verticle that was never started has nothing to retry")
        .isEqualTo(FetchItemBatch.EMPTY);
  }

  @Test
  void testDeferredItemsAfterARunThatDeferredItems() {
    usageDataProvider
        .getHarvestingConfig()
        .getSushiConfig()
        .setServiceType(WorkerVerticleITProviderRetryLater.SERVICE_TYPE);
    final var fetchList =
        List.of(
            new FetchItem("TR", "2025-01-01", "2025-01-31"),
            new FetchItem("DR", "2025-02-01", "2025-02-28"));
    final var workerVerticle =
        new WorkerVerticle(
            new CounterReportsClientStub(Future.succeededFuture(fetchList)),
            new UsageDataProvidersClientStub(false),
            "tenant",
            usageDataProvider,
            1,
            loadErrorHandling(Future.succeededFuture(new ErrorHandling())),
            FetchItemBatch.EMPTY,
            Optional::empty);

    final var previousClock = ClockProvider.getClock();
    ClockProvider.setClock(Clock.fixed(DUE_AT, ZoneOffset.UTC));
    try {
      runToEnd(workerVerticle).finished().await();
    } finally {
      ClockProvider.setClock(previousClock);
    }

    final var deferred = workerVerticle.deferredItems();
    assertThat(deferred.items())
        .as("... every item of the fetch list was deferred")
        .containsExactlyInAnyOrderElementsOf(fetchList);
    assertThat(deferred.retryCount())
        .as("... with the retry count the strategy gave them")
        .isEqualTo(1);
    assertThat(deferred.dueAt())
        .as("... due once the delay has passed")
        .isEqualTo(DUE_AT.plus(WorkerVerticleITProviderRetryLater.DELAY));
  }

  @Test
  void testDeferredItemsAfterAnAbortedRun() {
    usageDataProvider
        .getHarvestingConfig()
        .getSushiConfig()
        .setServiceType(WorkerVerticleITProviderRetryLater.SERVICE_TYPE);
    // a batch keeps its order, unlike a fetch list: both items are deferred before the third one's
    // 5 failed uploads abort the run
    final var deferredFirst = new FetchItem("TR", "2025-01-01", "2025-01-31");
    final var deferredSecond = new FetchItem("TR", "2025-02-01", "2025-02-28");
    final var abortingItem =
        new FetchItem("TR", WorkerVerticleITProviderRetryLater.UPLOAD_BEGIN, "2025-03-31");
    final var workerVerticle =
        new WorkerVerticle(
            new CounterReportsClientStub(Future.succeededFuture(List.of())),
            new UsageDataProvidersClientStub(false),
            "tenant",
            usageDataProvider,
            1,
            loadErrorHandling(Future.succeededFuture(new ErrorHandling())),
            new FetchItemBatch(List.of(deferredFirst, deferredSecond, abortingItem), 1, DUE_AT),
            Optional::empty);

    final var previousClock = ClockProvider.getClock();
    ClockProvider.setClock(Clock.fixed(DUE_AT, ZoneOffset.UTC));
    try {
      assertThatThrownBy(runToEnd(workerVerticle).finished()::await)
          .as("... the run was aborted")
          .hasMessage("Stopping after 5 failed uploads in a row");
    } finally {
      ClockProvider.setClock(previousClock);
    }

    assertThat(WorkerVerticleITProviderRetryLater.CLOSED.get())
        .as("... undeploying closed the endpoint")
        .isEqualTo(1);

    final var deferred = workerVerticle.deferredItems();
    assertThat(deferred.items())
        .as("... the items deferred before the abort are kept")
        .containsExactly(deferredFirst, deferredSecond);
    assertThat(deferred.retryCount())
        .as("... with the retry count the strategy gave them")
        .isEqualTo(2);
    assertThat(deferred.dueAt())
        .as("... due once the delay has passed")
        .isEqualTo(DUE_AT.plus(WorkerVerticleITProviderRetryLater.DELAY));
  }

  @Test
  void testGetFinishedWhenNeverStarted() {
    final var workerVerticle = createNeverStartedVerticle();

    assertThat(workerVerticle.getFinished().failed())
        .as("... a verticle that was never started can't finish")
        .isTrue();
  }

  private WorkerVerticle createNeverStartedVerticle() {
    return new WorkerVerticle(
        new CounterReportsClientStub(Future.succeededFuture(List.of())),
        new UsageDataProvidersClientStub(false),
        "tenant",
        usageDataProvider,
        1,
        loadErrorHandling(Future.succeededFuture(new ErrorHandling())),
        FetchItemBatch.EMPTY,
        Optional::empty);
  }

  @Test
  void testEndpointClosedWhenStartFailsAfterCreation() {
    final var workerVerticle =
        new WorkerVerticle(
            new CounterReportsClientStub(Future.succeededFuture(List.of())),
            new UsageDataProvidersClientStub(true),
            "tenant",
            usageDataProvider,
            1,
            loadErrorHandling(Future.succeededFuture(new ErrorHandling())),
            FetchItemBatch.EMPTY,
            Optional::empty);

    assertThatThrownBy(deploy(workerVerticle)::await).hasMessage(START_FAILURE);
    assertThat(WorkerVerticleITProviderLifecycle.CREATED.get()).isEqualTo(1);
    assertThat(WorkerVerticleITProviderLifecycle.CLOSED.get()).isEqualTo(1);
  }

  @Test
  void testDeploymentFailsIfEndpointProviderThrows() {
    // WorkerVerticleITProviderFailsInitialization throws in create()
    assertDeploymentFailsBeforeAnySideEffect("wvitpfailinit", "Initialization error");
  }

  @Test
  void testDeploymentFailsIfNoEndpointImplementationIsAvailable() {
    assertDeploymentFailsBeforeAnySideEffect(
        "unknownServiceType", "No service implementation available");
  }

  /**
   * Endpoint creation is the first step of {@link WorkerVerticle#start()}: if it fails, the
   * deployment fails and neither the harvesting date is updated nor the fetch list requested.
   */
  private void assertDeploymentFailsBeforeAnySideEffect(
      final String serviceType, final String expectedMessage) {
    usageDataProvider.getHarvestingConfig().getSushiConfig().setServiceType(serviceType);
    final var usageDataProvidersClient = new UsageDataProvidersClientStub(false);
    final var counterReportsClient =
        new CounterReportsClientStub(Future.succeededFuture(List.of()));
    final var workerVerticle =
        new WorkerVerticle(
            counterReportsClient,
            usageDataProvidersClient,
            "tenant",
            usageDataProvider,
            1,
            loadErrorHandling(Future.succeededFuture(new ErrorHandling())),
            FetchItemBatch.EMPTY,
            Optional::empty);

    assertThatThrownBy(deploy(workerVerticle)::await).hasMessageContaining(expectedMessage);
    assertThat(vertx.deploymentIDs()).isEmpty();
    assertThat(usageDataProvidersClient.harvestingDateUpdates.get()).isZero();
    assertThat(counterReportsClient.fetchListRequests.get()).isZero();
    assertThat(WorkerVerticleITProviderLifecycle.CREATED.get()).isZero();
  }

  /** Returns a loader that returns {@code result}. */
  private static ErrorHandlingLoader loadErrorHandling(final Future<ErrorHandling> result) {
    return context -> result;
  }

  private Future<String> deploy(final WorkerVerticle workerVerticle) {
    return vertx.deployVerticle(workerVerticle, new DeploymentOptions().setThreadingModel(WORKER));
  }

  /**
   * Acts as the deployer, like {@code HarvestProviderJob}: deploys the verticle, waits until its
   * run is over and then undeploys it, whether the run completed or failed.
   *
   * @return the deployment ID and the outcome of the run, already completed or failed
   */
  private Run runToEnd(final WorkerVerticle workerVerticle) {
    final String deploymentId = deploy(workerVerticle).await();
    final Future<Void> finished = workerVerticle.getFinished();
    try {
      finished.otherwiseEmpty().await();
    } finally {
      vertx.undeploy(deploymentId).await();
    }
    return new Run(deploymentId, finished);
  }

  private record Run(String deploymentId, Future<Void> finished) {}

  /**
   * Records harvesting date updates; if {@code failing}, throws synchronously instead. In a regular
   * run, that is the first call {@link WorkerVerticle#start()} makes after creating the endpoint; a
   * retry run doesn't make it.
   */
  private static class UsageDataProvidersClientStub implements ExtUsageDataProvidersClient {

    private final boolean failing;
    private final AtomicInteger harvestingDateUpdates = new AtomicInteger();

    UsageDataProvidersClientStub(final boolean failing) {
      this.failing = failing;
    }

    @Override
    public Future<Void> updateUDPLastHarvestingDate(UsageDataProvider udp, Date date) {
      if (failing) {
        throw new IllegalStateException(START_FAILURE);
      }
      harvestingDateUpdates.incrementAndGet();
      return Future.succeededFuture();
    }

    @Override
    public Future<UsageDataProviders> getActiveProviders() {
      throw new UnsupportedOperationException();
    }

    @Override
    public Future<UsageDataProvider> getActiveProviderById(String providerId) {
      throw new UnsupportedOperationException();
    }
  }

  /**
   * Returns the given fetch list result; an empty list makes a run end right after it started.
   * Records how often the fetch list was requested and with which {@code maxFailedAttempts}.
   */
  private static class CounterReportsClientStub implements ExtCounterReportsClient {

    private final Future<List<FetchItem>> fetchListResult;
    private final AtomicInteger fetchListRequests = new AtomicInteger();
    private final AtomicInteger uploads = new AtomicInteger();
    private final AtomicInteger requestedMaxFailedAttempts = new AtomicInteger(-1);

    CounterReportsClientStub(final Future<List<FetchItem>> fetchListResult) {
      this.fetchListResult = fetchListResult;
    }

    @Override
    public Future<List<FetchItem>> getFetchList(UsageDataProvider provider, int maxFailedAttempts) {
      fetchListRequests.incrementAndGet();
      requestedMaxFailedAttempts.set(maxFailedAttempts);
      return fetchListResult;
    }

    @Override
    public Future<CounterReport> getReport(CounterReport report, boolean tiny) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Future<HttpResponse<Buffer>> upsertReport(CounterReport report) {
      // every upload fails, so the Uploader aborts the run after 5 of them
      uploads.incrementAndGet();
      return Future.failedFuture(new IllegalStateException("upload failed"));
    }

    @Override
    public Future<List<YearMonth>> getValidMonths(
        String providerId,
        String reportName,
        String reportRelease,
        YearMonth start,
        YearMonth end,
        int maxFailedAttempts) {
      throw new UnsupportedOperationException();
    }
  }
}
