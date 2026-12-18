package com.streamarr.server.services.events.watchprogress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Watch State Changed Event Tests")
class WatchStateChangedEventTest {

  @Test
  @DisplayName("Should keep its item ids when the caller later changes the given set")
  void shouldKeepItsItemIdsWhenTheCallerLaterChangesTheGivenSet() {
    var itemId = UUID.randomUUID();
    var itemIds = new HashSet<>(Set.of(itemId));

    var event = defaultEventBuilder().itemIds(itemIds).build();
    itemIds.add(UUID.randomUUID());

    assertThat(event.itemIds()).containsExactly(itemId);
  }

  @Test
  @DisplayName("Should refuse to build when the account id is missing")
  void shouldRefuseToBuildWhenTheAccountIdIsMissing() {
    var builder =
        WatchStateChangedEvent.builder()
            .profileId(UUID.randomUUID())
            .itemIds(Set.of(UUID.randomUUID()));

    assertThatThrownBy(builder::build)
        .isInstanceOf(NullPointerException.class)
        .hasMessageStartingWith("accountId ");
  }

  @Test
  @DisplayName("Should refuse to build when the profile id is missing")
  void shouldRefuseToBuildWhenTheProfileIdIsMissing() {
    var builder =
        WatchStateChangedEvent.builder()
            .accountId(UUID.randomUUID())
            .itemIds(Set.of(UUID.randomUUID()));

    assertThatThrownBy(builder::build)
        .isInstanceOf(NullPointerException.class)
        .hasMessageStartingWith("profileId ");
  }

  @Test
  @DisplayName("Should refuse to build when the item ids are missing")
  void shouldRefuseToBuildWhenTheItemIdsAreMissing() {
    var builder =
        WatchStateChangedEvent.builder().accountId(UUID.randomUUID()).profileId(UUID.randomUUID());

    assertThatThrownBy(builder::build)
        .isInstanceOf(NullPointerException.class)
        .hasMessageStartingWith("itemIds ");
  }

  private static WatchStateChangedEvent.WatchStateChangedEventBuilder defaultEventBuilder() {
    return WatchStateChangedEvent.builder()
        .accountId(UUID.randomUUID())
        .profileId(UUID.randomUUID())
        .itemIds(Set.of(UUID.randomUUID()));
  }
}
