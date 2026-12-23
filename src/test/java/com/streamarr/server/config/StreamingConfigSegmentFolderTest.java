package com.streamarr.server.config;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StoredSegments.acceptedStreamSessionIn;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fixtures.StreamSessionFolders;
import com.streamarr.server.properties.StreamingProperties;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Streaming Config Segment Folder Tests")
class StreamingConfigSegmentFolderTest {

  private static final byte[] SEGMENT = "segment".getBytes();

  private final StreamingConfig config = new StreamingConfig();

  @Test
  @DisplayName(
      "Should delete what an earlier server process left when the server starts with a segment"
          + " folder of its own")
  void shouldDeleteWhatAnEarlierServerProcessLeftWhenTheServerStartsWithASegmentFolderOfItsOwn(
      @TempDir Path temp) {
    var segmentFolder = temp.resolve("segments");
    var properties =
        StreamingProperties.builder().segmentBasePath(segmentFolder.toString()).build();
    var storeOfEarlierProcess = config.segmentStore(properties);
    var sessionId = acceptedStreamSessionIn(storeOfEarlierProcess);
    try (var stored = storeOfEarlierProcess.prepareSegment(reg(sessionId), "720p/segment0.m4s")) {
      stored.append(ByteBuffer.wrap(SEGMENT));
      stored.publish();
    }

    var sessionFolder = StreamSessionFolders.onlyIn(segmentFolder);

    // Still open: the process ended before it published or discarded the upload.
    try (var unpublished =
        storeOfEarlierProcess.prepareSegment(reg(sessionId), "720p/segment1.m4s")) {
      unpublished.append(ByteBuffer.wrap(SEGMENT));
      config.segmentStore(properties);

      assertThat(sessionFolder).doesNotExist();
      assertThat(segmentFolder).isDirectoryNotContaining("glob:**/.upload-*");
    }
  }
}
