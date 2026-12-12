package com.streamarr.server.services.streaming.subtitle;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Subtitle Layer File Tests")
class SubtitleLayerFileTest {

  @Test
  @DisplayName("Should fail rather than serve a file when the opened file's length cannot be read")
  void shouldFailRatherThanServeAFileWhenTheOpenedFilesLengthCannotBeRead(@TempDir Path folder)
      throws IOException {
    var closed = FileChannel.open(Files.write(folder.resolve("font-7"), new byte[] {1, 2, 3}));
    closed.close();

    assertThatThrownBy(() -> SubtitleLayerFile.of(closed))
        .isInstanceOf(UncheckedIOException.class)
        .hasCauseInstanceOf(ClosedChannelException.class);
  }

  @Test
  @DisplayName("Should refuse to serve a file when no opened file is given")
  void shouldRefuseToServeAFileWhenNoOpenedFileIsGiven() {
    assertThatThrownBy(() -> SubtitleLayerFile.of(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("file");
  }
}
