package org.olf.erm.usage.harvester.endpoints;

import java.time.Duration;
import java.util.List;
import org.folio.rest.jaxrs.model.CounterReport;
import org.olf.erm.usage.harvester.FetchItem;
import org.slf4j.LoggerFactory;

/** The different error handling results we can return, indicating how to react to them */
public sealed interface ErrorHandlingResult {

  private static void requireNonNull(Object obj, String message) {
    if (obj == null) {
      final var e = new NullPointerException(message);
      LoggerFactory.getLogger(ErrorHandlingResult.class).warn(message, e);
      throw e;
    }
  }

  private static void requireArgument(boolean condition, String message) {
    if (!condition) {
      final var e = new IllegalArgumentException(message);
      LoggerFactory.getLogger(ErrorHandlingResult.class).warn(message, e);
      throw e;
    }
  }

  /**
   * Retry to fetch the items, but throttling the concurrency
   *
   * @param items the items to retry
   * @param retryCount the retry counter for the items
   */
  record Throttle(List<FetchItem> items, int retryCount) implements ErrorHandlingResult {

    public Throttle {
      requireNonNull(items, "items cannot be null");
      requireArgument(retryCount >= 0, "retryCount cannot be negative");
    }
  }

  /**
   * Retry to fetch the items
   *
   * @param items the items to retry
   */
  record RetryNow(List<FetchItem> items) implements ErrorHandlingResult {

    public RetryNow {
      requireNonNull(items, "items cannot be null");
    }
  }

  /**
   * Contains the failed reports and also throttles the concurrency
   *
   * @param reports the failed reports
   */
  record GiveUpSlowDown(List<CounterReport> reports) implements ErrorHandlingResult {

    public GiveUpSlowDown {
      requireNonNull(reports, "reports cannot be null");
    }
  }

  /**
   * Contains the failed reports, nothing else
   *
   * @param reports the failed reports
   */
  record GiveUp(List<CounterReport> reports) implements ErrorHandlingResult {

    public GiveUp {
      requireNonNull(reports, "reports cannot be null");
    }
  }

  /**
   * Retry to fetch the items later, in a separate retry run.
   *
   * @param items the items to retry
   * @param retryCount the retry counter the items get for the retry, usually the current count + 1
   * @param delay the exact minimum time to wait before the retry
   * @param reason a short description for logs, e.g. the COUNTER code and message
   */
  record RetryLater(List<FetchItem> items, int retryCount, Duration delay, String reason)
      implements ErrorHandlingResult {

    public RetryLater {
      requireNonNull(items, "items cannot be null");
      requireNonNull(delay, "delay cannot be null");
      requireNonNull(reason, "reason cannot be null");
      requireArgument(retryCount >= 0, "retryCount cannot be negative");
      requireArgument(!delay.isNegative(), "delay cannot be negative");
    }
  }
}
