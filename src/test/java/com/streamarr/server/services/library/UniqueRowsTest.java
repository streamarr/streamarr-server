package com.streamarr.server.services.library;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

@Tag("UnitTest")
@DisplayName("Unique rows")
class UniqueRowsTest {

  @Test
  @DisplayName("Should return the created row when no other writer stored it")
  void shouldReturnTheCreatedRowWhenNoOtherWriterStoredIt() {
    var row = UniqueRows.createOrUseStored(() -> "created", () -> Optional.of("stored"));

    assertThat(row).isEqualTo("created");
  }

  @Test
  @DisplayName("Should return the stored row when another writer stored it first")
  void shouldReturnTheStoredRowWhenAnotherWriterStoredItFirst() {
    var row =
        UniqueRows.<String>createOrUseStored(
            () -> {
              throw new DataIntegrityViolationException("duplicate key");
            },
            () -> Optional.of("stored"));

    assertThat(row).isEqualTo("stored");
  }

  @Test
  @DisplayName("Should rethrow the violation when no stored row explains it")
  void shouldRethrowTheViolationWhenNoStoredRowExplainsIt() {
    var violation = new DataIntegrityViolationException("not-null violation");

    assertThatThrownBy(
            () ->
                UniqueRows.<String>createOrUseStored(
                    () -> {
                      throw violation;
                    },
                    Optional::empty))
        .isSameAs(violation);
  }
}
