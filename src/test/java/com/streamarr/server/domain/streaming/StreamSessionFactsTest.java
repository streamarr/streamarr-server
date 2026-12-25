package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.copyLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.mintHandle;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Session Facts Tests")
class StreamSessionFactsTest {
  @Test
  @DisplayName("Should keep its facts when the stream session plays on")
  void shouldKeepItsFactsWhenTheStreamSessionPlaysOn() {
    var session = defaultSessionBuilder().build();
    var atTheStart = session.facts();

    session.updatePlaybackState(40, PlaybackState.PLAYING);
    session.tryMarkShortCopy(new ShortCopy(47, Duration.ofSeconds(96), true));
    session.markLastSegmentWithSourceMedia(12);
    session.setHandle(mintHandle(1L, TranscodeStatus.ACTIVE));

    assertThat(session.facts()).isEqualTo(atTheStart);
  }

  @Test
  @DisplayName("Should differ from the earlier start's facts when a stream session starts again")
  void shouldDifferFromTheEarlierStartsFactsWhenAStreamSessionStartsAgain() {
    var earlier = defaultSessionBuilder().build();
    var startedAgain =
        defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(earlier.getStreamSessionId()))
            .build();

    assertThat(earlier.facts().registration()).isEqualTo(earlier.getRegistration());
    assertThat(startedAgain.facts().registration())
        .isEqualTo(startedAgain.getRegistration())
        .isNotEqualTo(earlier.getRegistration());
    assertThat(startedAgain.facts().streamSessionId()).isEqualTo(earlier.facts().streamSessionId());
  }

  @Test
  @DisplayName("Should require a name when looking up a playlist rendition")
  void shouldRequireANameWhenLookingUpAPlaylistRendition() {
    var facts = defaultSessionBuilder().build().facts();

    assertThatNullPointerException()
        .isThrownBy(() -> facts.audioRenditionNamed(null))
        .withMessageContaining("name");
  }

  // ADR 0050: Auto's encoded lower variants sit beside a copy, which is the default variant.
  @Test
  @DisplayName("Should name only the encoded variants as lower variants when a copy lists them")
  void shouldNameOnlyTheEncodedVariantsAsLowerVariantsWhenACopyListsThem() {
    var session = copyLadderSessionBuilder().build();
    var facts = session.facts();

    assertThat(facts.lowerVariantEncodeOf("720p"))
        .isPresent()
        .isEqualTo(session.getTranscodeDecision().lowerVariantEncode());
    assertThat(facts.lowerVariantEncodeOf(StreamSession.defaultVariant())).isEmpty();
  }

  @Test
  @DisplayName("Should name no lower variant when the stream session encodes its whole ladder")
  void shouldNameNoLowerVariantWhenTheStreamSessionEncodesItsWholeLadder() {
    var facts = defaultLadderSessionBuilder().build().facts();

    assertThat(facts.lowerVariantEncodeOf("720p")).isEmpty();
  }

  // ADR 0045: the player reads the source file itself, so no transcode decision lists an encode.
  @Test
  @DisplayName("Should name no lower variant when the stream session sends the source file itself")
  void shouldNameNoLowerVariantWhenTheStreamSessionSendsTheSourceFileItself() {
    var facts = directPlaySessionBuilder().build().facts();

    assertThat(facts.lowerVariantEncodeOf("720p")).isEmpty();
  }
}
