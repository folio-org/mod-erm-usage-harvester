package org.olf.erm.usage.harvester.periodic;

import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.List;
import java.util.Objects;
import org.olf.erm.usage.harvester.FetchItem;

/**
 * Converts the items of a retry run to and from a JSON string. Quartz keeps them in a job's {@code
 * JobDataMap}, which the Hazelcast job store serializes, so it only holds plain values.
 */
final class RetryItemsCodec {

  private static final String REPORT_TYPE = "reportType";
  private static final String BEGIN = "begin";
  private static final String END = "end";

  /**
   * @param items the items to retry
   * @return the items as a JSON array string
   */
  static String encode(final List<FetchItem> items) {
    final var array = new JsonArray();
    items.forEach(
        item ->
            array.add(
                new JsonObject()
                    .put(REPORT_TYPE, item.reportType())
                    .put(BEGIN, item.begin())
                    .put(END, item.end())));
    return array.encode();
  }

  /**
   * @param json a JSON string created by {@link #encode(List)}
   * @return the items, in their original order
   * @throws IllegalArgumentException if the string is not valid
   */
  static List<FetchItem> decode(final String json) {
    try {
      return new JsonArray(json)
          .stream()
              .map(JsonObject.class::cast)
              .map(
                  item ->
                      new FetchItem(
                          Objects.requireNonNull(item.getString(REPORT_TYPE), REPORT_TYPE),
                          Objects.requireNonNull(item.getString(BEGIN), BEGIN),
                          Objects.requireNonNull(item.getString(END), END)))
              .toList();
    } catch (DecodeException | ClassCastException | NullPointerException e) {
      throw new IllegalArgumentException("Invalid retry items: " + json, e);
    }
  }

  private RetryItemsCodec() {}
}
