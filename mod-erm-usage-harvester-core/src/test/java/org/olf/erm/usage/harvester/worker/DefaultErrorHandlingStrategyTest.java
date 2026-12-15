package org.olf.erm.usage.harvester.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.GiveUp;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.GiveUpSlowDown;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.RetryLater;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.RetryNow;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.Throttle;

import java.time.Duration;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.folio.rest.jaxrs.model.ApiException;
import org.folio.rest.jaxrs.model.HarvestingConfig;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.folio.rest.jaxrs.model.WaitOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.endpoints.CounterApiException;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingStrategy;
import org.olf.erm.usage.harvester.endpoints.InvalidReportException;
import org.olf.erm.usage.harvester.endpoints.ServiceEndpointException;
import org.olf.erm.usage.harvester.endpoints.TooManyRequestsException;
import org.olf.erm.usage.harvester.errorhandling.ErrorHandlingDefaults;

/** Tests {@link DefaultErrorHandlingStrategy}. */
class DefaultErrorHandlingStrategyTest {

  private static final UsageDataProvider USAGE_DATA_PROVIDER =
      new UsageDataProvider()
          .withId("provider-id")
          .withHarvestingConfig(new HarvestingConfig().withReportRelease("5"));

  private static final FetchItem FETCH_ITEM_TR = new FetchItem("TR", "2025-01-01", "2025-01-31");

  private static final FetchItem FETCH_ITEM_DR = new FetchItem("DR", "2025-01-01", "2025-03-31");

  private final ErrorHandlingStrategy strategy =
      new DefaultErrorHandlingStrategy(
          USAGE_DATA_PROVIDER, ErrorHandlingDefaults.counterExceptionOptions());

  @Test
  void testTooManyRequestsReturnsThrottleWhileRetriesRemain() {
    var result =
        strategy.handleDownloadError(FETCH_ITEM_TR, 0, new TooManyRequestsException("Slow down"));

    assertResult(
        result,
        Throttle.class,
        throttle -> {
          assertThat(throttle.items()).containsExactly(FETCH_ITEM_TR);
          assertThat(throttle.retryCount()).isEqualTo(1);
        });
  }

  @Test
  void testTooManyRequestsReturnsThrottleForEachRetryBelowThreshold() {
    var result =
        strategy.handleDownloadError(FETCH_ITEM_TR, 1, new TooManyRequestsException("Slow down"));

    assertResult(
        result,
        Throttle.class,
        throttle -> {
          assertThat(throttle.items()).containsExactly(FETCH_ITEM_TR);
          assertThat(throttle.retryCount()).isEqualTo(2);
        });
  }

  @Test
  void testTooManyRequestsReturnsGiveUpSlowDownWhenRetriesExhausted() {
    var result =
        strategy.handleDownloadError(FETCH_ITEM_TR, 2, new TooManyRequestsException("Slow down"));

    assertResult(
        result,
        GiveUpSlowDown.class,
        giveUpSlowDown ->
            assertThat(giveUpSlowDown.reports())
                .singleElement()
                .satisfies(
                    cr -> {
                      assertThat(cr.getReportName()).isEqualTo("TR");
                      assertThat(cr.getYearMonth()).isEqualTo("2025-01");
                      assertThat(cr.getFailedReason()).isEqualTo("Slow down");
                      assertThat(cr.getProviderId()).isEqualTo("provider-id");
                      assertThat(cr.getRelease()).isEqualTo("5");
                    }));
  }

  @Test
  void testTooManyRequestsGiveUpSlowDownCreatesReportPerExpandedMonth() {
    var result =
        strategy.handleDownloadError(FETCH_ITEM_DR, 2, new TooManyRequestsException("Slow down"));

    assertResult(
        result,
        GiveUpSlowDown.class,
        giveUpSlowDown ->
            assertThat(giveUpSlowDown.reports())
                .hasSize(3)
                .allSatisfy(cr -> assertThat(cr.getFailedReason()).isEqualTo("Slow down"))
                .extracting("yearMonth")
                .containsExactly("2025-01", "2025-02", "2025-03"));
  }

  @Test
  void testInvalidReportReturnsGiveUpForSingleMonthItem() {
    var result =
        strategy.handleDownloadError(
            FETCH_ITEM_TR, 0, new InvalidReportException("Invalid report"));

    assertResult(
        result,
        GiveUp.class,
        giveUp ->
            assertThat(giveUp.reports())
                .singleElement()
                .satisfies(
                    cr -> {
                      assertThat(cr.getReportName()).isEqualTo("TR");
                      assertThat(cr.getYearMonth()).isEqualTo("2025-01");
                      assertThat(cr.getFailedReason())
                          .isEqualTo("Report not valid: Invalid report");
                    }));
  }

  @Test
  void testInvalidReportReturnsRetryNowForMultiMonthItem() {
    var result =
        strategy.handleDownloadError(
            FETCH_ITEM_DR, 0, new InvalidReportException("Invalid report"));

    assertResult(
        result,
        RetryNow.class,
        retryNow ->
            assertThat(retryNow.items())
                .containsExactly(
                    new FetchItem("DR", "2025-01-01", "2025-01-31"),
                    new FetchItem("DR", "2025-02-01", "2025-02-28"),
                    new FetchItem("DR", "2025-03-01", "2025-03-31")));
  }

  @Test
  void testUnknownErrorReturnsGiveUpWithFailedReportPerExpandedMonth() {
    var result =
        strategy.handleDownloadError(
            FETCH_ITEM_DR, 0, new RuntimeException("Something went wrong"));

    assertResult(
        result,
        GiveUp.class,
        giveUp ->
            assertThat(giveUp.reports())
                .hasSize(3)
                .allSatisfy(
                    cr -> {
                      assertThat(cr.getReportName()).isEqualTo("DR");
                      assertThat(cr.getFailedReason()).isEqualTo("Something went wrong");
                    })
                .extracting("yearMonth")
                .containsExactly("2025-01", "2025-02", "2025-03"));
  }

  @Test
  void testUnknownErrorWithoutMessageUsesToString() {
    var error = new RuntimeException();

    var result = strategy.handleDownloadError(FETCH_ITEM_TR, 0, error);

    assertResult(
        result,
        GiveUp.class,
        giveUp ->
            assertThat(giveUp.reports())
                .singleElement()
                .satisfies(cr -> assertThat(cr.getFailedReason()).isEqualTo(error.toString())));
  }

  @ParameterizedTest
  @MethodSource("tooManyRequestsCounterApiExceptions")
  void testCounterApiExceptionTooManyRequestsReturnsThrottle(CounterApiException e) {
    var result = strategy.handleDownloadError(FETCH_ITEM_TR, 0, e);

    assertResult(
        result,
        Throttle.class,
        throttle -> {
          assertThat(throttle.items()).containsExactly(FETCH_ITEM_TR);
          assertThat(throttle.retryCount()).isEqualTo(1);
        });
  }

  @ParameterizedTest
  @MethodSource("tooManyRequestsCounterApiExceptions")
  void testCounterApiExceptionTooManyRequestsReturnsGiveUpSlowDownWhenRetriesExhausted(
      CounterApiException e) {
    var result = strategy.handleDownloadError(FETCH_ITEM_DR, 2, e);

    assertResult(
        result,
        GiveUpSlowDown.class,
        giveUpSlowDown ->
            assertThat(giveUpSlowDown.reports())
                .hasSize(3)
                .allSatisfy(cr -> assertThat(cr.getFailedReason()).isEqualTo(e.getMessage()))
                .extracting("yearMonth")
                .containsExactly("2025-01", "2025-02", "2025-03"));
  }

  @ParameterizedTest
  @MethodSource("counterApiExceptions")
  void testCounterApiExceptionReturnsGiveUpForSingleMonthItem(CounterApiException e) {
    var result = strategy.handleDownloadError(FETCH_ITEM_TR, 0, e);

    assertResult(
        result,
        GiveUp.class,
        giveUp ->
            assertThat(giveUp.reports())
                .singleElement()
                .satisfies(
                    cr -> {
                      assertThat(cr.getReportName()).isEqualTo("TR");
                      assertThat(cr.getYearMonth()).isEqualTo("2025-01");
                      assertThat(cr.getFailedReason()).isEqualTo(e.getMessage());
                    }));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"Too Many Requests", "TOO MANY REQUESTS", "Client has made too many requests"})
  void testCounterApiExceptionWithAliasIgnoresCase(String message) {
    var e = header("[{\"Code\":2000,\"Message\":\"" + message + "\"}]");

    var result = strategy.handleDownloadError(FETCH_ITEM_DR, 0, e);

    assertThat(result).isInstanceOf(Throttle.class);
  }

  @Test
  void testCounterApiExceptionInReportHeaderWithMessageOnlyAliasReturnsThrottle() {
    var e = header("[{\"Message\":\"Client has made too many requests\"}]");

    var result = strategy.handleDownloadError(FETCH_ITEM_DR, 0, e);

    assertResult(
        result,
        Throttle.class,
        throttle -> assertThat(throttle.items()).containsExactly(FETCH_ITEM_DR));
  }

  @ParameterizedTest
  @MethodSource("counterApiExceptions")
  void testCounterApiExceptionReturnsRetryNowForMultiMonthItem(CounterApiException e) {
    var result = strategy.handleDownloadError(FETCH_ITEM_DR, 0, e);

    assertResult(
        result,
        RetryNow.class,
        retryNow ->
            assertThat(retryNow.items())
                .containsExactly(
                    new FetchItem("DR", "2025-01-01", "2025-01-31"),
                    new FetchItem("DR", "2025-02-01", "2025-02-28"),
                    new FetchItem("DR", "2025-03-01", "2025-03-31")));
  }

  @ParameterizedTest
  @MethodSource("counterApiExceptions")
  void testCounterApiExceptionAddsApiExceptionsToFailedReport(CounterApiException e) {
    var result = strategy.handleDownloadError(FETCH_ITEM_TR, 0, e);

    assertResult(
        result,
        GiveUp.class,
        giveUp ->
            assertThat(giveUp.reports())
                .singleElement()
                .satisfies(
                    cr -> {
                      assertThat(cr.getFailedReason()).isEqualTo(e.getMessage());
                      assertThat(cr.getApiExceptions())
                          .extracting(ApiException::getCode)
                          .containsExactlyElementsOf(e.codes());
                    }));
  }

  @Test
  void testCounterApiExceptionMapsAllFieldsToApiException() {
    var e =
        header(
            "[{\"Code\":3030,\"Message\":\"No Usage Available for Requested Dates\","
                + "\"Data\":\"No usage for 2025-01\",\"Help_URL\":\"https://example.org/help\"}]");

    var result = strategy.handleDownloadError(FETCH_ITEM_TR, 0, e);

    assertResult(
        result,
        GiveUp.class,
        giveUp ->
            assertThat(giveUp.reports())
                .singleElement()
                .satisfies(
                    cr ->
                        assertThat(cr.getApiExceptions())
                            .singleElement()
                            .satisfies(
                                apiException -> {
                                  assertThat(apiException.getCode()).isEqualTo(3030);
                                  assertThat(apiException.getMessage())
                                      .isEqualTo("No Usage Available for Requested Dates");
                                  assertThat(apiException.getData())
                                      .isEqualTo("No usage for 2025-01");
                                  assertThat(apiException.getHelpUrl())
                                      .isEqualTo("https://example.org/help");
                                })));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "[{\"Code\":3030}]",
        "[{\"Code\":3030,\"Message\":null,\"Data\":null}]",
        "[{\"Code\":3030,\"Message\":\"\",\"Data\":\"\"}]",
        "[{\"Code\":3030,\"Message\":\"  \\t\",\"Data\":\" \\n \"}]",
        "[{\"Code\":3030,\"Message\":null,\"Data\":null,\"Help_URL\":null}]",
        "[{\"Code\":3030,\"Message\":\"\",\"Data\":\"\",\"Help_URL\":\"\"}]",
        "[{\"Code\":3030,\"Message\":\"  \\t\",\"Data\":\" \\n \",\"Help_URL\":\" \"}]"
      })
  void testCounterApiExceptionWithoutOptionalFieldsHasNoOptionalFields(String exceptionsJson) {
    var result = strategy.handleDownloadError(FETCH_ITEM_TR, 0, header(exceptionsJson));

    assertResult(
        result,
        GiveUp.class,
        giveUp ->
            assertThat(giveUp.reports())
                .singleElement()
                .satisfies(
                    cr ->
                        assertThat(cr.getApiExceptions())
                            .singleElement()
                            .satisfies(
                                apiException -> {
                                  assertThat(apiException.getCode()).isEqualTo(3030);
                                  assertThat(apiException.getMessage()).isNull();
                                  assertThat(apiException.getData()).isNull();
                                  assertThat(apiException.getHelpUrl()).isNull();
                                })));
  }

  @Test
  void testCounterApiExceptionSkipsExceptionsWithoutCode() {
    var e =
        header(
            "[{\"Message\":\"No code here\"},{\"Code\":3031},{\"Code\":\"x\",\"Message\":\"y\"}]");

    var result = strategy.handleDownloadError(FETCH_ITEM_TR, 0, e);

    assertResult(
        result,
        GiveUp.class,
        giveUp ->
            assertThat(giveUp.reports())
                .singleElement()
                .satisfies(
                    cr ->
                        assertThat(cr.getApiExceptions())
                            .extracting(ApiException::getCode)
                            .containsExactly(3031)));
  }

  @Test
  void testCounterApiExceptionWithoutAnyCodeAddsNoApiExceptions() {
    var e = header("[{\"Message\":\"No code here\"}]");

    var result = strategy.handleDownloadError(FETCH_ITEM_TR, 0, e);

    assertResult(
        result,
        GiveUp.class,
        giveUp ->
            assertThat(giveUp.reports())
                .singleElement()
                .satisfies(cr -> assertThat(cr.getApiExceptions()).isNull()));
  }

  @Test
  void testCounterApiExceptionTooManyRequestsAddsApiExceptionsToEachExpandedMonth() {
    var e = header("[{\"Code\":1020,\"Message\":\"Client has made too many requests\"}]");

    var result = strategy.handleDownloadError(FETCH_ITEM_DR, 2, e);

    assertResult(
        result,
        GiveUpSlowDown.class,
        giveUpSlowDown ->
            assertThat(giveUpSlowDown.reports())
                .hasSize(3)
                .allSatisfy(
                    cr ->
                        assertThat(cr.getApiExceptions())
                            .singleElement()
                            .satisfies(
                                apiException -> {
                                  assertThat(apiException.getCode()).isEqualTo(1020);
                                  assertThat(apiException.getMessage())
                                      .isEqualTo("Client has made too many requests");
                                })));
  }

  @ParameterizedTest
  @MethodSource("nonCounterApiExceptions")
  void testNonCounterApiExceptionAddsNoApiExceptions(Throwable t) {
    var result = strategy.handleDownloadError(FETCH_ITEM_TR, 0, t);

    assertResult(
        result,
        GiveUp.class,
        giveUp ->
            assertThat(giveUp.reports())
                .singleElement()
                .satisfies(cr -> assertThat(cr.getApiExceptions()).isNull()));
  }

  @Test
  void testTooManyRequestsExceptionAddsNoApiExceptions() {
    var result =
        strategy.handleDownloadError(FETCH_ITEM_TR, 2, new TooManyRequestsException("Slow down"));

    assertResult(
        result,
        GiveUpSlowDown.class,
        giveUpSlowDown ->
            assertThat(giveUpSlowDown.reports())
                .singleElement()
                .satisfies(cr -> assertThat(cr.getApiExceptions()).isNull()));
  }

  @ParameterizedTest(name = "{0}, retry count {1}")
  @MethodSource("retryLaterCounterApiExceptionsWithRetriesRemaining")
  void testRetryLaterCodeReturnsRetryLaterWhileRetriesRemain(
      CounterApiException e, int retryCount) {
    final int code = e.codes().getFirst();

    var result = strategy.handleDownloadError(FETCH_ITEM_TR, retryCount, e);

    assertResult(
        result,
        RetryLater.class,
        retryLater -> {
          assertThat(retryLater.items()).containsExactly(FETCH_ITEM_TR);
          assertThat(retryLater.retryCount()).isEqualTo(retryCount + 1);
          assertThat(retryLater.delay()).isEqualTo(Duration.ofMinutes(30));
          assertThat(retryLater.reason()).startsWith("COUNTER " + code + ": ");
        });
  }

  @ParameterizedTest
  @MethodSource("retryLaterCounterApiExceptions")
  void testRetryLaterCodeReturnsGiveUpWhenRetriesExhausted(CounterApiException e) {
    var result =
        strategy.handleDownloadError(FETCH_ITEM_TR, DefaultErrorHandlingStrategy.MAX_RETRIES, e);

    assertResult(
        result,
        GiveUp.class,
        giveUp ->
            assertThat(giveUp.reports())
                .singleElement()
                .satisfies(
                    cr -> {
                      assertThat(cr.getYearMonth()).isEqualTo("2025-01");
                      assertThat(cr.getFailedReason()).isEqualTo(e.getMessage());
                      assertThat(cr.getApiExceptions())
                          .extracting(ApiException::getCode)
                          .containsExactlyElementsOf(e.codes());
                    }));
  }

  @Test
  void testRetryLaterDefersAMultiMonthItemWhole() {
    var result = strategy.handleDownloadError(FETCH_ITEM_DR, 0, header("[{\"Code\":1011}]"));

    assertResult(
        result,
        RetryLater.class,
        retryLater -> assertThat(retryLater.items()).containsExactly(FETCH_ITEM_DR));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "[{\"Code\":1000,\"Message\":\"m\"},{\"Code\":1011,\"Message\":\"m\"}] | 10 | 1000",
        "[{\"Code\":1011,\"Message\":\"m\"},{\"Code\":1000,\"Message\":\"m\"}] | 20 | 1011",
        "[{\"Code\":3030,\"Message\":\"m\"},{\"Code\":1011,\"Message\":\"m\"}] | 20 | 1011",
        "[{\"Message\":\"m\"},{\"Code\":1000,\"Message\":\"m\"}] | 10 | 1000",
        "[{\"Code\":1010,\"Message\":\"m\"},{\"Code\":1011,\"Message\":\"m\"}] | 15 | 1010",
        "[{\"Code\":3030,\"Message\":\"m\"},{\"Code\":1010,\"Message\":\"m\"}] | 15 | 1010"
      })
  void testRetryLaterWaitsForTheFirstRetryLaterCodeReceived(
      String exceptionsJson, int expectedWaitMinutes, int expectedCode) {
    final var options =
        ErrorHandlingDefaults.counterExceptionOptions()
            .withCode1000(new WaitOption().withWaitMinutes(10))
            .withCode1010(new WaitOption().withWaitMinutes(15))
            .withCode1011(new WaitOption().withWaitMinutes(20));
    final var strategyWithOptions = new DefaultErrorHandlingStrategy(USAGE_DATA_PROVIDER, options);

    var result = strategyWithOptions.handleDownloadError(FETCH_ITEM_TR, 0, header(exceptionsJson));

    assertResult(
        result,
        RetryLater.class,
        retryLater -> {
          assertThat(retryLater.delay()).isEqualTo(Duration.ofMinutes(expectedWaitMinutes));
          assertThat(retryLater.reason()).isEqualTo("COUNTER " + expectedCode + ": m");
        });
  }

  @Test
  void testTooManyRequestsTakesPrecedenceOverRetryLaterCodes() {
    var result =
        strategy.handleDownloadError(FETCH_ITEM_TR, 0, header("[{\"Code\":1011},{\"Code\":1020}]"));

    assertThat(result).isInstanceOf(Throttle.class);
  }

  private static <T extends ErrorHandlingResult> void assertResult(
      final ErrorHandlingResult result, final Class<T> clazz, final Consumer<T> requirements) {
    assertThat(result).isInstanceOfSatisfying(clazz, requirements);
  }

  private static Stream<Arguments> nonCounterApiExceptions() {
    return Stream.of(
        arguments(named("InvalidReportException", new InvalidReportException("Invalid"))),
        arguments(named("ServiceEndpointException", new ServiceEndpointException(500, "Err", "x"))),
        arguments(named("RuntimeException", new RuntimeException("Something went wrong"))));
  }

  private static Stream<Arguments> counterApiExceptions() {
    var body = "{\"Code\":3030,\"Message\":\"No Usage Available for Requested Dates\"}";
    return Stream.of(
        arguments(named("in report header", header("[" + body + "]"))),
        arguments(named("in bare body with 2xx", bare(200, body))),
        arguments(
            named(
                "in bare body with error status",
                bare(401, "{\"Code\":2010,\"Message\":\"Requestor is Not Authorized\"}"))));
  }

  private static Stream<Arguments> retryLaterCounterApiExceptions() {
    return Stream.of(1000, 1010, 1011)
        .flatMap(
            code -> {
              var body = "{\"Code\":" + code + ",\"Message\":\"Try again later\"}";
              return Stream.of(
                  arguments(named(code + " in report header", header("[" + body + "]"))),
                  arguments(named(code + " in bare body with 2xx", bare(200, body))),
                  arguments(named(code + " in bare body with error status", bare(503, body))));
            });
  }

  /** Each retry-later exception with each retry count that still allows a retry */
  private static Stream<Arguments> retryLaterCounterApiExceptionsWithRetriesRemaining() {
    return retryLaterCounterApiExceptions()
        .flatMap(
            exception ->
                IntStream.range(0, DefaultErrorHandlingStrategy.MAX_RETRIES)
                    .mapToObj(retryCount -> arguments(exception.get()[0], retryCount)));
  }

  private static Stream<Arguments> tooManyRequestsCounterApiExceptions() {
    return Stream.of(
        arguments(named("1020 in report header", header("[{\"Code\":1020}]"))),
        arguments(named("1020 in bare body with 2xx", bare(200, "{\"Code\":1020}"))),
        arguments(named("1020 in bare body with 4xx", bare(400, "{\"Code\":1020}"))),
        arguments(named("1020 not first", header("[{\"Code\":3030},{\"Code\":1020}]"))),
        arguments(
            named(
                "message mentions too many requests",
                header("{\"Code\":3030,\"Message\":\"Error: too many requests\"}"))),
        arguments(named("HTTP 429 with other code", bare(429, "{\"Code\":3030}"))));
  }

  private static CounterApiException header(String exceptionsJson) {
    return CounterApiException.fromReportHeader(exceptionsJson).orElseThrow();
  }

  private static CounterApiException bare(int statusCode, String body) {
    return CounterApiException.fromBareBody(statusCode, "Some Status", body).orElseThrow();
  }
}
