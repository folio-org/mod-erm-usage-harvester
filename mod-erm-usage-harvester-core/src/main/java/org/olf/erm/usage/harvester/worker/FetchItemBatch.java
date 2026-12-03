package org.olf.erm.usage.harvester.worker;

import static org.olf.erm.usage.harvester.worker.WorkerController.DeferredQueueItem;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import org.olf.erm.usage.harvester.FetchItem;

/**
 * Fetch items that share one retry count.
 *
 * @param items the items to fetch
 * @param retryCount the retry count of all items
 * @param dueAt the earliest point in time the items may be fetched; {@code null} for {@link #EMPTY}
 *     and for the items a retry run starts with
 */
public record FetchItemBatch(List<FetchItem> items, int retryCount, Instant dueAt) {

  static final FetchItemBatch EMPTY = new FetchItemBatch(List.of(), 0, null);

  /**
   * @return the empty retry item batch
   */
  public static FetchItemBatch empty() {
    return EMPTY;
  }

  /**
   * @param items the fetch items to be queued
   * @param retryCount the overall retry count
   * @return a batch of fetch items
   */
  public static FetchItemBatch of(final List<FetchItem> items, final int retryCount) {
    return items.isEmpty() ? EMPTY : new FetchItemBatch(items, retryCount, null);
  }

  /**
   * @param deferredItems the deferred queue items
   * @return a batch of the deferred fetch items, with the highest retry count and the latest due
   *     time among them
   */
  static FetchItemBatch of(final List<DeferredQueueItem> deferredItems) {
    if (deferredItems.isEmpty()) {
      return EMPTY;
    }

    final var items = deferredItems.stream().map(DeferredQueueItem::item).toList();
    final var retryCount = getMaxRetryCount(deferredItems);
    final var dueAt = getLatestDueTime(deferredItems);
    return new FetchItemBatch(items, retryCount, dueAt);
  }

  private static int getMaxRetryCount(final List<DeferredQueueItem> deferredItems) {
    return deferredItems.stream()
        .map(DeferredQueueItem::retryCount)
        .max(Integer::compare)
        .orElseThrow();
  }

  private static Instant getLatestDueTime(final List<DeferredQueueItem> deferredItems) {
    return deferredItems.stream()
        .map(DeferredQueueItem::dueAt)
        .max(Comparator.naturalOrder())
        .orElseThrow();
  }

  /**
   * @return {@code true} if the list of fetch items is empty, {@code false} otherwise
   */
  public boolean isEmpty() {
    return items.isEmpty();
  }

  /**
   * @return {@code true} if the list of fetch items is present and not empty, {@code false}
   *     otherwise
   */
  boolean isPresent() {
    return !items.isEmpty();
  }
}
