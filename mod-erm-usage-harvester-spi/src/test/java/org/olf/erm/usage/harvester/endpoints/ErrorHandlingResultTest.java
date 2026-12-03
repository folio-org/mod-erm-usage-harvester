package org.olf.erm.usage.harvester.endpoints;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.time.Duration;
import java.util.List;
import org.folio.rest.jaxrs.model.CounterReport;
import org.junit.jupiter.api.Test;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.GiveUp;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.GiveUpSlowDown;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.RetryLater;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.RetryNow;
import org.olf.erm.usage.harvester.endpoints.ErrorHandlingResult.Throttle;

/** Test the argument checks of the {@link ErrorHandlingResult} implementations. */
class ErrorHandlingResultTest {

  private static final List<FetchItem> ITEMS =
      List.of(new FetchItem("TR", "2025-01-01", "2025-01-31"));

  private static final List<CounterReport> REPORTS = List.of(new CounterReport());

  private static final Duration DELAY = Duration.ofMinutes(30);

  private static final String REASON = "Report Queued for Processing";

  @Test
  void testThrottleNullChecks() {
    assertThatNoException().isThrownBy(() -> new Throttle(ITEMS, 1));
    assertThatNullPointerException()
        .isThrownBy(() -> new Throttle(null, 1))
        .withMessage("items cannot be null");
  }

  @Test
  void testThrottleRetryCountCheck() {
    assertThatNoException().isThrownBy(() -> new Throttle(ITEMS, 0));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Throttle(ITEMS, -1))
        .withMessage("retryCount cannot be negative");
  }

  @Test
  void testRetryNowNullChecks() {
    assertThatNoException().isThrownBy(() -> new RetryNow(ITEMS));
    assertThatNullPointerException()
        .isThrownBy(() -> new RetryNow(null))
        .withMessage("items cannot be null");
  }

  @Test
  void testGiveUpSlowDownNullChecks() {
    assertThatNoException().isThrownBy(() -> new GiveUpSlowDown(REPORTS));
    assertThatNullPointerException()
        .isThrownBy(() -> new GiveUpSlowDown(null))
        .withMessage("reports cannot be null");
  }

  @Test
  void testGiveUpNullChecks() {
    assertThatNoException().isThrownBy(() -> new GiveUp(REPORTS));
    assertThatNullPointerException()
        .isThrownBy(() -> new GiveUp(null))
        .withMessage("reports cannot be null");
  }

  @Test
  void testRetryLaterNullChecks() {
    assertThatNoException().isThrownBy(() -> new RetryLater(ITEMS, 1, DELAY, REASON));
    assertThatNullPointerException()
        .isThrownBy(() -> new RetryLater(null, 1, DELAY, REASON))
        .withMessage("items cannot be null");
    assertThatNullPointerException()
        .isThrownBy(() -> new RetryLater(ITEMS, 1, null, REASON))
        .withMessage("delay cannot be null");
    assertThatNullPointerException()
        .isThrownBy(() -> new RetryLater(ITEMS, 1, DELAY, null))
        .withMessage("reason cannot be null");
  }

  @Test
  void testRetryLaterRangeChecks() {
    assertThatNoException().isThrownBy(() -> new RetryLater(ITEMS, 0, Duration.ZERO, REASON));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new RetryLater(ITEMS, -1, DELAY, REASON))
        .withMessage("retryCount cannot be negative");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new RetryLater(ITEMS, 1, Duration.ofSeconds(-1), REASON))
        .withMessage("delay cannot be negative");
  }
}
