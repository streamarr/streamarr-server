package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Session Facts Tests")
class StreamSessionFactsTest {
  private static final Duration FIXED_END = Duration.ofSeconds(96);

  @Test
  @DisplayName("Should keep its facts when the stream session plays on")
  void shouldKeepItsFactsWhenTheStreamSessionPlaysOn() {
    var session = defaultSessionBuilder().build();
    var atTheStart = session.facts();

    session.updatePlaybackState(40, PlaybackState.PLAYING);
    session.tryMarkShortCopy(new ShortCopy(47, FIXED_END, true));
    session.markLastSegmentWithSourceMedia(12);
    session.setHandle(new TranscodeHandle(1L, UUID.randomUUID(), TranscodeStatus.ACTIVE, 12));

    assertThat(session.facts()).isEqualTo(atTheStart);
  }

  @Test
  @DisplayName("Should differ from the earlier start's facts when a stream session starts again")
  void shouldDifferFromTheEarlierStartsFactsWhenAStreamSessionStartsAgain() {
    var earlier = defaultSessionBuilder().build();
    var startedAgain =
        defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(earlier.getSessionId()))
            .build();

    assertThat(startedAgain.facts()).isNotEqualTo(earlier.facts());
    assertThat(startedAgain.facts().streamSessionId()).isEqualTo(earlier.facts().streamSessionId());
  }

  @Test
  @DisplayName("Should end at the fixed media end when the stream session delivers HLS")
  void shouldEndAtTheFixedMediaEndWhenTheStreamSessionDeliversHls() {
    var facts = defaultSessionBuilder().fixedMediaEnd(Optional.of(FIXED_END)).build().facts();

    assertThat(facts.mediaEnd()).isEqualTo(FIXED_END);
  }

  @Test
  @DisplayName("Should end where the source file ends when the stream session plays it directly")
  void shouldEndWhereTheSourceFileEndsWhenTheStreamSessionPlaysItDirectly() {
    var session = directPlaySessionBuilder().fixedMediaEnd(Optional.of(FIXED_END)).build();

    assertThat(session.facts().mediaEnd())
        .isEqualTo(session.getMediaProbe().directPlayMediaEnd())
        .isNotEqualTo(FIXED_END);
  }
}
