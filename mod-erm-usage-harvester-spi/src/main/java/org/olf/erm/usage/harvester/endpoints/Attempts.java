package org.olf.erm.usage.harvester.endpoints;

/**
 * How often fetching an item has already been tried again, passed to the {@link
 * ErrorHandlingStrategy} with every error.
 *
 * @param throttleCount how often the item was throttled in the current run (see {@link
 *     ErrorHandlingResult.Throttle}); starts at 0 in every run
 * @param retryCount how often the item was retried later in a retry run (see {@link
 *     ErrorHandlingResult.RetryLater}); carried over from run to run
 */
public record Attempts(int throttleCount, int retryCount) {

  /** No attempts yet: the item is fetched for the first time. */
  public static final Attempts NONE = new Attempts(0, 0);

  /**
   * @param throttleCount the new throttle count
   * @return these attempts with the given throttle count
   */
  public Attempts withThrottleCount(final int throttleCount) {
    return new Attempts(throttleCount, retryCount);
  }
}
