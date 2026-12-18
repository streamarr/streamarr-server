package com.streamarr.server.fixtures;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Library File Subject Tests")
class LibraryFileSubjectTest {

  private static final UUID LIBRARY_ID = UUID.fromString("7f3c2a9e-1b4d-4e8f-9a6c-0d5e2f1b3a7c");

  @Test
  @DisplayName("Should match the documented test vector when the path is plain ASCII")
  void shouldMatchTheDocumentedTestVectorWhenThePathIsPlainAscii() {
    var path = "/media/film.mkv".getBytes(StandardCharsets.US_ASCII);

    assertThat(LibraryFileSubject.of(LIBRARY_ID, path))
        .isEqualTo(
            "streamarr.library.files.7f3c2a9e-1b4d-4e8f-9a6c-0d5e2f1b3a7c."
                + "d1b37919088f8e49902dba276c17df33ce9ab6cde4dbfd8872af4aab7e72bf42");
  }

  @Test
  @DisplayName("Should hash the raw bytes when the path is not valid UTF-8")
  void shouldHashTheRawBytesWhenThePathIsNotValidUtf8() {
    var path = "/media/Am\u00e9lie.mkv".getBytes(StandardCharsets.ISO_8859_1);

    assertThat(LibraryFileSubject.of(LIBRARY_ID, path))
        .isEqualTo(
            "streamarr.library.files.7f3c2a9e-1b4d-4e8f-9a6c-0d5e2f1b3a7c."
                + "266f5e17d38978bb6773fd7dba2850e2d8f598547b7e98b625d4050f4347c0e8");
  }
}
