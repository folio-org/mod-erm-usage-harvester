package org.olf.erm.usage.harvester.periodic;

import io.vertx.core.Future;
import org.quartz.JobExecutionException;

/**
 * Handles the failures {@link Future#await()} throws in jobs and job listeners: it rethrows a
 * future's cause as is, checked exceptions and {@link InterruptedException} included, and clears
 * the interrupt flag.
 */
final class AwaitFailuresUtil {

  /**
   * Wraps a failure from {@link Future#await()}, which rethrows a future's cause as is, checked
   * exceptions and {@link InterruptedException} included. Restores the interrupt flag if the thread
   * was interrupted.
   */
  static JobExecutionException jobFailure(final Exception e) {
    restoreInterrupt(e);
    return new JobExecutionException(e);
  }

  /** Like {@link #jobFailure(Exception)}, with a message. */
  static JobExecutionException jobFailure(final String message, final Exception e) {
    restoreInterrupt(e);
    return new JobExecutionException(message, e);
  }

  /**
   * Restores the interrupt flag, which {@link Future#await()} clears, if {@code e} is an interrupt
   *
   * @return {@code true} if it was an {@link InterruptedException}, {@code false} otherwise
   */
  static boolean restoreInterrupt(final Exception e) {
    if (e instanceof InterruptedException) {
      Thread.currentThread().interrupt();
      return true;
    }
    return false;
  }

  private AwaitFailuresUtil() {}
}
