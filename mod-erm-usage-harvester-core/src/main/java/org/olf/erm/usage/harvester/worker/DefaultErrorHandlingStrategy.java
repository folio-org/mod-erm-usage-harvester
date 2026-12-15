package org.olf.erm.usage.harvester.worker;

import static java.util.Objects.requireNonNull;
import static java.util.function.Predicate.not;
import static org.apache.commons.lang3.StringUtils.abbreviate;
import static org.olf.erm.usage.harvester.DateUtil.getYearMonthFromString;
import static org.olf.erm.usage.harvester.ExceptionUtil.getMessageOrToString;
import static org.olf.erm.usage.harvester.endpoints.CounterApiException.CounterException;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingConstants.MAX_ERROR_BODY_LENGTH;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.GiveUp;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.RetryLater;
import static org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.RetryNow;
import static org.olf.erm.usage.harvester.endpoints.ServiceEndpoint.createCounterReport;
import static org.olf.erm.usage.harvester.endpoints.TooManyRequestsException.TOO_MANY_REQUEST_ERROR_CODE;
import static org.olf.erm.usage.harvester.endpoints.TooManyRequestsException.TOO_MANY_REQUEST_STR;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.folio.rest.jaxrs.model.ApiException;
import org.folio.rest.jaxrs.model.CounterExceptionOptions;
import org.folio.rest.jaxrs.model.CounterReport;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.folio.rest.jaxrs.model.WaitOption;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.endpoints.CounterApiException;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingStrategy;
import org.olf.erm.usage.harvester.endpoints.InvalidReportException;
import org.olf.erm.usage.harvester.endpoints.ServiceEndpoint;
import org.olf.erm.usage.harvester.endpoints.TooManyRequestsException;

/**
 * The harvester's error handling strategy, used unless the {@link ServiceEndpoint} ships its own
 * (see {@link ServiceEndpoint#getErrorHandlingStrategy(UsageDataProvider)}).
 */
final class DefaultErrorHandlingStrategy implements ErrorHandlingStrategy {

  /** TODO (UIEUS-431): Replace with a more general retry limit */
  private static final int RETRY_COUNT_TOO_MANY_REQUESTS = 2;

  /** How often an item deferred is retried before the harvester gives up on it */
  static final int MAX_RETRIES = 3;

  private final UsageDataProvider usageDataProvider;

  /** The wait before a retry, per COUNTER exception code that defers an item */
  private final Map<Integer, WaitOption> retryLaterWaits;

  /**
   * @param usageDataProvider the provider failed reports are created for
   * @param options the effective options per COUNTER exception code for this provider, with every
   *     option set
   */
  DefaultErrorHandlingStrategy(
      UsageDataProvider usageDataProvider, CounterExceptionOptions options) {
    this.usageDataProvider = requireNonNull(usageDataProvider);
    this.retryLaterWaits =
        Map.of(
            1000, requireNonNull(options.getCode1000(), "code1000 must be set"),
            1010, requireNonNull(options.getCode1010(), "code1010 must be set"),
            1011, requireNonNull(options.getCode1011(), "code1011 must be set"));
  }

  /** Dispatches the error to the matching handler by its type. */
  @Override
  public ErrorHandlingResult handleDownloadError(
      final FetchItem fetchItem, final int retryCount, final Throwable t) {
    return switch (t) {
      case CounterApiException e -> handleCounterApiException(fetchItem, retryCount, e);
      case TooManyRequestsException e -> handleTooManyRequests(fetchItem, retryCount, e);
      case InvalidReportException e -> handleInvalidReport(fetchItem, e);
      default -> handleUnknownError(fetchItem, t);
    };
  }

  /**
   * Handles an invalid report, e.g. one with exceptions in its header. Multi-month items are split
   * into single months and retried; a single month gives up.
   */
  private ErrorHandlingResult handleInvalidReport(final FetchItem fetchItem, final Throwable t) {
    final var expanded = fetchItem.expand();
    if (expanded.size() <= 1) {
      final var reports = createFailedReports(expanded, t, usageDataProvider);
      return new GiveUp(reports);
    }

    return new RetryNow(expanded);
  }

  /**
   * Handles a {@link CounterApiException} the same way in every delivery situation:
   *
   * <ol>
   *   <li>Too many requests (429/1020) throttles ({@link #isTooManyRequests(CounterApiException)}).
   *   <li>1000 (Service Not Available), 1010 (Service Busy) and 1011 (Report Queued for Processing)
   *       defer the whole item for the wait of the first of these codes received (their order
   *       encodes importance), up to {@link #MAX_RETRIES} times; then it gives up.
   *   <li>Anything else is handled like an invalid report.
   * </ol>
   *
   * <p>More targeted handling based on the exception codes is still open, see UIEUS-431 and
   * UIEUS-499.
   */
  private ErrorHandlingResult handleCounterApiException(
      final FetchItem fetchItem, final int retryCount, final CounterApiException e) {
    if (isTooManyRequests(e)) {
      return handleTooManyRequests(fetchItem, retryCount, e);
    }

    return firstRetryLaterException(e)
        // 'RetryLater' (or 'GiveUp' once the retries are used up) if a code defers the item
        .map(exception -> handleRetryLater(fetchItem, retryCount, exception, e))
        // handled like an invalid report otherwise
        .orElseGet(() -> handleInvalidReport(fetchItem, e));
  }

  /** TODO (UIEUS-431): Remove this */
  private boolean isTooManyRequests(CounterApiException e) {
    return Integer.valueOf(429).equals(e.statusCode())
        || e.containsCode(TOO_MANY_REQUEST_ERROR_CODE)
        || e.exceptions().stream()
            .anyMatch(
                x ->
                    x.message() != null
                        && x.message().toLowerCase(Locale.ROOT).contains(TOO_MANY_REQUEST_STR));
  }

  /** TODO (UIEUS-431): Remove this */
  private ErrorHandlingResult handleTooManyRequests(
      final FetchItem fetchItem, final int retryCount, final Throwable t) {
    if (retryCount < RETRY_COUNT_TOO_MANY_REQUESTS) {
      return new ErrorHandlingResult.Throttle(List.of(fetchItem), retryCount + 1);
    }

    final var reports = createFailedReports(fetchItem, t, usageDataProvider);
    return new ErrorHandlingResult.GiveUpSlowDown(reports);
  }

  /**
   * @return the first received exception whose code defers an item, in the provider's order, or
   *     empty if there is none
   */
  private Optional<CounterException> firstRetryLaterException(final CounterApiException e) {
    return e.exceptions().stream()
        .filter(x -> x.code() != null && retryLaterWaits.containsKey(x.code()))
        .findFirst();
  }

  /**
   * Defers the whole item for the wait of {@code exception}'s code while retries remain, otherwise
   * gives up on it.
   */
  private ErrorHandlingResult handleRetryLater(
      final FetchItem fetchItem,
      final int retryCount,
      final CounterException exception,
      final CounterApiException e) {
    if (retryCount >= MAX_RETRIES) {
      final var reports = createFailedReports(fetchItem, e, usageDataProvider);
      return new GiveUp(reports);
    }

    final var wait = Duration.ofMinutes(retryLaterWaits.get(exception.code()).getWaitMinutes());
    final var reason = "COUNTER " + exception.code() + ": " + exception.message();
    return new RetryLater(List.of(fetchItem), retryCount + 1, wait, reason);
  }

  private ErrorHandlingResult handleUnknownError(final FetchItem fetchItem, final Throwable t) {
    final var reports = createFailedReports(fetchItem, t, usageDataProvider);
    return new ErrorHandlingResult.GiveUp(reports);
  }

  private static List<CounterReport> createFailedReports(
      final FetchItem item, final Throwable t, final UsageDataProvider usageDataProvider) {
    return createFailedReports(item.expand(), t, usageDataProvider);
  }

  private static List<CounterReport> createFailedReports(
      final List<FetchItem> items, final Throwable t, final UsageDataProvider usageDataProvider) {
    return items.stream()
        .map(
            i ->
                createCounterReport(
                        null, i.reportType(), usageDataProvider, getYearMonthFromString(i.begin()))
                    .withFailedReason(getMessageOrToString(t))
                    .withApiExceptions(toApiExceptions(t).orElse(null)))
        .toList();
  }

  /**
   * @return an optional list of {@link ApiException}, all of which at least provide an error code
   */
  private static Optional<List<ApiException>> toApiExceptions(final Throwable t) {
    if (!(t instanceof CounterApiException counterApiException)) {
      return Optional.empty();
    }

    final var counterExceptions =
        counterApiException.exceptions().stream()
            .flatMap(exception -> toApiException(exception).stream())
            .toList();

    return Optional.of(counterExceptions).filter(not(List::isEmpty));
  }

  /**
   * @return an optional so we can skip exceptions without error code
   */
  private static Optional<ApiException> toApiException(final CounterException e) {
    if (e.code() == null) {
      return Optional.empty();
    }

    return Optional.of(
        new ApiException()
            .withCode(e.code())
            .withMessage(toNonBlankString(e.message()).orElse(null))
            .withData(toNonBlankString(e.data()).orElse(null))
            .withHelpUrl(toNonBlankString(e.helpUrl()).orElse(null)));
  }

  private static Optional<String> toNonBlankString(final String text) {
    return Optional.ofNullable(text)
        .filter(not(String::isBlank))
        .map(t -> abbreviate(t, MAX_ERROR_BODY_LENGTH));
  }
}
