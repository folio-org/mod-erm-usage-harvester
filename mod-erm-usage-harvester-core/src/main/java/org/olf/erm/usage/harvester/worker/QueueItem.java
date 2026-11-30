package org.olf.erm.usage.harvester.worker;

import java.util.List;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.endpoints.Attempts;
import org.olf.erm.usage.harvester.worker.WorkerVerticle.ParkedItem;

/**
 * Item to be put to the queue
 *
 * @param item the fetch item
 * @param attempts how often fetching the item has already been tried again
 */
public record QueueItem(FetchItem item, Attempts attempts) {

  /**
   * Turns a list of {@link FetchItem} items into a list of {@link QueueItem} items.
   *
   * @param itemList the list of fetch items
   * @param attempts the attempts every item gets
   * @return the list of queue items
   */
  static List<QueueItem> createQueueItemList(
      final List<FetchItem> itemList, final Attempts attempts) {
    return itemList.stream().map(item -> new QueueItem(item, attempts)).toList();
  }

  /**
   * Turns parked items into queue items, keeping each item's retry count. The throttle count starts
   * at 0, since throttling starts fresh in every run. Due time and reason are not needed in the
   * queue.
   *
   * @param parked the parked items
   * @return the list of queue items, in the same order
   */
  public static List<QueueItem> fromParked(final List<ParkedItem> parked) {
    return parked.stream()
        .map(p -> new QueueItem(p.item(), new Attempts(0, p.retryCount())))
        .toList();
  }

  /**
   * @param item the fetch item
   * @param throttleCount the throttle count; the retry count is 0
   * @return the new queue item
   */
  static QueueItem of(final FetchItem item, final int throttleCount) {
    return new QueueItem(item, new Attempts(throttleCount, 0));
  }
}
