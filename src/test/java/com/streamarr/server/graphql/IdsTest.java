package com.streamarr.server.graphql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("GraphQL ID Tests")
class IdsTest {

  @Test
  @DisplayName("Should read the UUID when the ID is a canonical lowercase UUID")
  void shouldReadTheUuidWhenTheIdIsACanonicalLowercaseUuid() {
    var id = UUID.randomUUID();

    assertThat(Ids.canonicalUuid(id.toString())).contains(id);
  }

  @ParameterizedTest(name = "\"{0}\"")
  @ValueSource(
      strings = {
        "5E474EFA-DF47-407A-9716-B97FB2F04E12",
        "5e474efa-df47-407a-9716-B97FB2F04E12",
        "1-2-3-4-5",
        "5e474efadf47407a9716b97fb2f04e12",
        "{5e474efa-df47-407a-9716-b97fb2f04e12}",
        " 5e474efa-df47-407a-9716-b97fb2f04e12",
        "5e474efa-df47-407a-9716-b97fb2f04e12 ",
        "05e474efa-df47-407a-9716-b97fb2f04e12",
        "not-a-uuid",
        ""
      })
  @DisplayName("Should read no UUID when the ID is not a canonical lowercase UUID")
  void shouldReadNoUuidWhenTheIdIsNotACanonicalLowercaseUuid(String id) {
    assertThat(Ids.canonicalUuid(id)).isEmpty();
  }
}
