package org.olf.erm.usage.harvester.periodic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.olf.erm.usage.harvester.FetchItem;

/** Test class for {@link RetryItemsCodec} */
class RetryItemsCodecTest {

  @Test
  void testRoundTrip() {
    final var items =
        List.of(
            new FetchItem("TR", "2025-01-01", "2025-01-31"),
            new FetchItem("DR", "2025-02-01", "2025-02-28"));

    assertThat(RetryItemsCodec.decode(RetryItemsCodec.encode(items)))
        .as("... the items survive encoding, in their order")
        .containsExactlyElementsOf(items);
  }

  @Test
  void testEmptyList() {
    assertThat(RetryItemsCodec.decode(RetryItemsCodec.encode(List.of()))).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"not json", "{}", "[1]", "[{\"reportType\":\"TR\",\"begin\":\"2025-01-01\"}]"})
  void testInvalidInput(final String json) {
    assertThatThrownBy(() -> RetryItemsCodec.decode(json))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
