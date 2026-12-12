package com.streamarr.server.services.streaming.subtitle;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream session subtitle attempts")
class StreamSessionSubtitleAttemptsTest {

  private final FakeRuntimeStreamSessionRegistry sessions = new FakeRuntimeStreamSessionRegistry();
  private final StreamSessionSubtitleAttempts attempts =
      new StreamSessionSubtitleAttempts(sessions);

  @Test
  @DisplayName(
      "Should list the attempt folder each live stream session names when the sessions serve"
          + " subtitles")
  void shouldListTheAttemptFolderEachLiveStreamSessionNamesWhenTheSessionsServeSubtitles() {
    var english = new SubtitleAttemptFolder(UUID.randomUUID(), UUID.randomUUID());
    var french = new SubtitleAttemptFolder(UUID.randomUUID(), UUID.randomUUID());
    sessions.save(sessionServing(english, 0, 1));
    sessions.save(sessionServing(french, 0));
    sessions.save(StreamSessionFixture.defaultSessionBuilder().build());

    var inUse = attempts.attemptFoldersInUse();

    assertThat(inUse).containsExactlyInAnyOrder(english, french);
  }

  @Test
  @DisplayName(
      "Should list the attempt folder a live stream session names when its extraction failed")
  void shouldListTheAttemptFolderALiveStreamSessionNamesWhenItsExtractionFailed() {
    var failed = new SubtitleAttemptFolder(UUID.randomUUID(), UUID.randomUUID());
    sessions.save(sessionServing(failed));

    var inUse = attempts.attemptFoldersInUse();

    assertThat(inUse).containsExactly(failed);
  }

  private static StreamSession sessionServing(SubtitleAttemptFolder folder, int... trackNumbers) {
    var renditions =
        Arrays.stream(trackNumbers)
            .mapToObj(
                trackNumber ->
                    SubtitleRendition.builder()
                        .trackNumber(trackNumber)
                        .name(new RenditionName("Track " + trackNumber, Set.of()))
                        .languageTag(Optional.empty())
                        .build())
            .toList();
    return StreamSessionFixture.defaultSessionBuilder()
        .mediaFileId(folder.mediaFileId())
        .subtitles(StreamSessionSubtitles.of(folder.attemptId(), renditions))
        .build();
  }
}
