package com.streamarr.server.services.streaming.remote;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Remote Image Subtitle Format Mapper Tests")
class RemoteImageSubtitleFormatMapperTest {

  // A job names a format and a worker lists the same contract value, so each domain format must
  // come back from the value that it is sent as.
  @ParameterizedTest
  @EnumSource(ImageSubtitleFormat.class)
  @DisplayName("Should read back each format when it goes through the worker contract")
  void shouldReadBackEachFormatWhenItGoesThroughTheWorkerContract(ImageSubtitleFormat format) {
    var sent = RemoteImageSubtitleFormatMapper.toProto(format);

    assertThat(RemoteImageSubtitleFormatMapper.fromProto(sent)).contains(format);
  }

  // A newer worker can list a value that this server's contract does not know.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  @ParameterizedTest
  @EnumSource(
      value = com.streamarr.transcode.v1.ImageSubtitleFormat.class,
      names = {"IMAGE_SUBTITLE_FORMAT_UNSPECIFIED", "UNRECOGNIZED"})
  @DisplayName("Should name no format when a worker lists a value that the domain does not name")
  void shouldNameNoFormatWhenAWorkerListsAValueThatTheDomainDoesNotName(
      com.streamarr.transcode.v1.ImageSubtitleFormat listed) {
    assertThat(RemoteImageSubtitleFormatMapper.fromProto(listed)).isEmpty();
  }
}
