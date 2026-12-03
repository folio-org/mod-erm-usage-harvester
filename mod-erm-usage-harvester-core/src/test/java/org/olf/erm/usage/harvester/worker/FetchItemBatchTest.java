package org.olf.erm.usage.harvester.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.olf.erm.usage.harvester.worker.WorkerController.DeferredQueueItem;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.olf.erm.usage.harvester.FetchItem;

/** Test class for {@link FetchItemBatch} */
class FetchItemBatchTest {

  private static final Instant DUE_AT = Instant.parse("2025-02-01T10:30:00Z");

  @Test
  void testFetchItemBatchOfDeferredItems() {
    final var first = new FetchItem("TR", "2025-01-01", "2025-01-31");
    final var second = new FetchItem("DR", "2025-02-01", "2025-02-28");
    final var later = DUE_AT.plusSeconds(60);

    final var batch =
        FetchItemBatch.of(
            List.of(
                new DeferredQueueItem(first, 3, DUE_AT), new DeferredQueueItem(second, 1, later)));

    assertThat(batch.items()).as("... all items are in the batch").containsExactly(first, second);
    assertThat(batch.retryCount()).as("... the highest retry count is used").isEqualTo(3);
    assertThat(batch.dueAt()).as("... the batch is due when the last item is due").isEqualTo(later);
  }

  @Test
  void testFetchItemBatchOfNoDeferredItems() {
    final var batch = FetchItemBatch.of(List.of());

    assertThat(batch)
        .as("... the shared empty instance is returned")
        .isSameAs(FetchItemBatch.EMPTY);
    assertThat(batch.isEmpty()).as("... the batch is empty").isTrue();
    assertThat(batch.isPresent()).as("... the batch is not present").isFalse();
  }
}
