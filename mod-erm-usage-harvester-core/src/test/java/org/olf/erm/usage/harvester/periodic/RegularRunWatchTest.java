package org.olf.erm.usage.harvester.periodic;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;

/** Test class for {@link RegularRunWatch} */
class RegularRunWatchTest {

  private static final Duration INTERVAL = Duration.ofMillis(10);
  private static final String TENANT = "tenant";
  private static final String PROVIDER = "provider";

  private ScheduledExecutorService timer;

  @BeforeEach
  void setUp() {
    timer = Executors.newSingleThreadScheduledExecutor();
  }

  @AfterEach
  void tearDown() {
    timer.shutdownNow();
  }

  @Test
  void testCallsBackOnceWhenRequested() throws InterruptedException {
    final var checks = new AtomicInteger();
    final var callbacks = new AtomicInteger();
    final var called = new CountDownLatch(1);

    try (var watch =
        new RegularRunWatch(
            () -> checks.incrementAndGet() >= 3,
            () -> {
              callbacks.incrementAndGet();
              called.countDown();
            },
            INTERVAL,
            timer)) {
      assertThat(called.await(1, TimeUnit.SECONDS)).as("... the callback was called").isTrue();
      final var checksAtCallback = checks.get();
      sleep(5 * INTERVAL.toMillis());

      assertThat(watch.wasRequested()).isTrue();
      assertThat(callbacks).as("... only once").hasValue(1);
      assertThat(checks).as("... and it stopped checking").hasValue(checksAtCallback);
    }
  }

  @Test
  void testDoesNotCallBackWithoutRequest() {
    final var checks = new AtomicInteger();

    try (var watch =
        new RegularRunWatch(
            () -> checks.incrementAndGet() < 0,
            () -> {
              throw new AssertionError("must not be called");
            },
            INTERVAL,
            timer)) {
      sleep(5 * INTERVAL.toMillis());

      assertThat(checks).as("... it keeps checking").hasValueGreaterThan(1);
      assertThat(watch.wasRequested()).isFalse();
    }
  }

  @Test
  void testDoesNotCallBackAfterClose() {
    final var requested = new AtomicBoolean();
    final var callbacks = new AtomicInteger();

    final var watch =
        new RegularRunWatch(requested::get, callbacks::incrementAndGet, INTERVAL, timer);
    watch.close();
    requested.set(true);
    sleep(5 * INTERVAL.toMillis());

    assertThat(callbacks).hasValue(0);
    assertThat(watch.wasRequested()).isFalse();
  }

  @Test
  void testKeepsCheckingIfCheckFails() throws InterruptedException {
    final var checks = new AtomicInteger();
    final var called = new CountDownLatch(1);

    try (var watch =
        new RegularRunWatch(
            () -> {
              if (checks.incrementAndGet() < 3) {
                throw new IllegalStateException("job store unavailable");
              }
              return true;
            },
            called::countDown,
            INTERVAL,
            timer)) {
      assertThat(called.await(1, TimeUnit.SECONDS))
          .as("... a failing check is logged, the next one succeeds")
          .isTrue();
      assertThat(watch.wasRequested()).isTrue();
    }
  }

  @Test
  void testIsRegularRunRequested() throws SchedulerException {
    final Scheduler scheduler = TestSchedulers.newUnstartedScheduler();
    try {
      assertThat(RegularRunWatch.isRegularRunRequested(scheduler, TENANT, PROVIDER)).isFalse();

      HarvestDeferredStartJob.schedule(scheduler, TENANT, PROVIDER);

      assertThat(RegularRunWatch.isRegularRunRequested(scheduler, TENANT, PROVIDER))
          .as("... the deferred start exists")
          .isTrue();
    } finally {
      scheduler.shutdown();
    }
  }

  @Test
  void testIsRegularRunRequestedIsFalseIfJobStoreFails() throws SchedulerException {
    final Scheduler scheduler = TestSchedulers.newUnstartedScheduler();
    scheduler.shutdown();

    assertThat(RegularRunWatch.isRegularRunRequested(scheduler, TENANT, PROVIDER))
        .as("... the failure is only logged, the run goes on")
        .isFalse();
  }

  private static void sleep(final long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
