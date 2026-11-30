package org.olf.erm.usage.harvester.periodic;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Watches a running retry run and calls a callback once a regular run of the same provider is
 * requested, so that the retry run can give way to it.
 *
 * <p>The request may come in on any module instance, and only the Quartz job store is shared
 * between them. So the watch checks every {@link SchedulingUtil#CHECK_INTERVAL} whether the
 * provider's deferred start {@code start::<providerId>} exists. The checks run on one shared timer
 * thread, not on the Quartz thread of the run.
 *
 * <pre>{@code
 * try (var watch = RegularRunWatch.start(scheduler, tenantId, providerId, worker::cancel)) {
 *   await(worker.getFinished());
 * }
 * }</pre>
 */
final class RegularRunWatch implements AutoCloseable {

  private static final Logger LOGGER = LoggerFactory.getLogger(RegularRunWatch.class);

  private static final ScheduledExecutorService TIMER =
      Executors.newSingleThreadScheduledExecutor(
          runnable -> {
            final var thread = new Thread(runnable, "regular-run-watch");
            thread.setDaemon(true);
            return thread;
          });

  /** Checks whether a regular run was requested. */
  @FunctionalInterface
  interface Check {
    boolean isRegularRunRequested() throws SchedulerException;
  }

  private final AtomicBoolean requested = new AtomicBoolean();
  private volatile boolean closed;
  private final ScheduledFuture<?> checks;

  /**
   * Starts watching the provider. Close the watch when the run has ended.
   *
   * @param onRequested called once, from the timer thread, when a regular run was requested
   * @return the running watch
   */
  static RegularRunWatch start(
      final Scheduler scheduler,
      final String tenantId,
      final String providerId,
      final Runnable onRequested) {
    return new RegularRunWatch(
        () -> isRegularRunRequested(scheduler, tenantId, providerId),
        onRequested,
        SchedulingUtil.CHECK_INTERVAL,
        TIMER);
  }

  /**
   * @return {@code true} if a regular run of the provider was requested, i.e. its deferred start
   *     exists
   * @throws SchedulerException if the job store can't be read
   */
  static boolean isRegularRunRequested(
      final Scheduler scheduler, final String tenantId, final String providerId)
      throws SchedulerException {
    return scheduler.checkExists(HarvestDeferredStartJob.startJobKey(tenantId, providerId));
  }

  /** Only used directly by tests, to pass a short interval and an own timer. */
  RegularRunWatch(
      final Check check,
      final Runnable onRequested,
      final Duration interval,
      final ScheduledExecutorService timer) {
    final var millis = interval.toMillis();
    this.checks =
        timer.scheduleWithFixedDelay(
            () -> checkOnce(check, onRequested), millis, millis, TimeUnit.MILLISECONDS);
  }

  /** Runs one check; after a positive one, calls the callback and stops checking. */
  private void checkOnce(final Check check, final Runnable onRequested) {
    if (closed || requested.get()) {
      return;
    }
    try {
      if (check.isRegularRunRequested() && requested.compareAndSet(false, true)) {
        checks.cancel(false);
        onRequested.run();
      }
    } catch (SchedulerException | RuntimeException e) {
      LOGGER.warn(
          "Can't check whether a regular run was requested, checking again: {}", e.getMessage());
    }
  }

  /**
   * @return {@code true} if a regular run was requested and the callback was called
   */
  boolean wasRequested() {
    return requested.get();
  }

  /** Stops checking. The callback isn't called afterwards. */
  @Override
  public void close() {
    closed = true;
    checks.cancel(false);
  }
}
