package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.services.streaming.AudioSessionRig.SURROUND;
import static com.streamarr.server.services.streaming.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.AudioSessionRig.sessionWith;
import static com.streamarr.server.services.streaming.AudioSessionRig.upTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.ReplacementAudioTrack;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * ADR 0043's replacement audio tracks: the tracks that get no audio rendition, which only a stream
 * session that replaces the current one plays, as its default track.
 */
@Tag("UnitTest")
@DisplayName("Audio Replacement Track Tests")
class AudioReplacementTrackTest {

  private static final Duration VIDEO_END = Duration.ofSeconds(100);
  private static final Duration LATE_END = Duration.ofSeconds(130);
  private static final Duration LESS_LATE_END = Duration.ofSeconds(112);

  private final AudioSessionRig rig = new AudioSessionRig();

  @BeforeEach
  void deliverAudioRenditions() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
  }

  @Test
  @DisplayName(
      "Should list a track that ends a segment or more after the video and the default track as a"
          + " replacement audio track")
  void shouldListATrackThatEndsASegmentOrMoreAfterTheVideoAndTheDefaultTrackAsAReplacement() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).endTime(Optional.of(VIDEO_END)),
                    track("fre").endTime(Optional.of(LATE_END)))
                .videoEnd(Optional.of(VIDEO_END))
                .probe(defaultProbeBuilder().duration(LATE_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(session.getReplacementAudioTracks())
        .containsExactly(
            ReplacementAudioTrack.builder()
                .position(1)
                .name("French")
                .languageTag(Optional.of("fr"))
                .mediaEnd(LATE_END)
                .build());
  }

  // The stream session's own media end lies at the default track's end, so each replacement audio
  // track names the end of a stream session that plays it instead.
  @Test
  @DisplayName(
      "Should give each replacement audio track the media end of a stream session that plays it")
  void shouldGiveEachReplacementAudioTrackTheMediaEndOfAStreamSessionThatPlaysIt() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).endTime(Optional.of(VIDEO_END)),
                    track("fre").endTime(Optional.of(LATE_END)),
                    untagged().endTime(Optional.of(LESS_LATE_END)))
                .videoEnd(Optional.of(VIDEO_END))
                .probe(defaultProbeBuilder().duration(LATE_END))
                .scannedEnds(true)
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(session.getMediaEnd()).isLessThan(LESS_LATE_END);
    assertThat(session.getReplacementAudioTracks())
        .containsExactly(
            ReplacementAudioTrack.builder()
                .position(1)
                .name("French")
                .languageTag(Optional.of("fr"))
                .mediaEnd(LATE_END)
                .build(),
            ReplacementAudioTrack.builder()
                .position(2)
                .name("Unknown")
                .languageTag(Optional.empty())
                .mediaEnd(LESS_LATE_END)
                .build());
  }

  // The audio renditions and the replacement audio tracks share one menu, so they share one set of
  // names (ADR 0114).
  @Test
  @DisplayName(
      "Should name a replacement audio track apart from an audio rendition whose name it would"
          + " share")
  void shouldNameAReplacementAudioTrackApartFromAnAudioRenditionWhoseNameItWouldShare() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).endTime(Optional.of(VIDEO_END)),
                    english("ac3", SURROUND).endTime(Optional.of(LATE_END)))
                .videoEnd(Optional.of(VIDEO_END))
                .probe(defaultProbeBuilder().duration(LATE_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(session.getReplacementAudioTracks())
        .extracting(ReplacementAudioTrack::name)
        .containsExactly("English · AC-3 5.1 2");
  }

  @Test
  @DisplayName("Should list no replacement audio track when every audio track has a rendition")
  void shouldListNoReplacementAudioTrackWhenEveryAudioTrackHasARendition() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).endTime(Optional.of(VIDEO_END)),
                    track("fre").endTime(Optional.of(VIDEO_END)))
                .videoEnd(Optional.of(VIDEO_END))
                .probe(defaultProbeBuilder().duration(VIDEO_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(session.getReplacementAudioTracks()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should list no replacement audio track when the stream session multiplexes its audio")
  void shouldListNoReplacementAudioTrackWhenTheStreamSessionMultiplexesItsAudio() {
    rig.transcodeExecutor().setDeliversAudioRenditions(false);

    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).endTime(Optional.of(VIDEO_END)),
                    track("fre").endTime(Optional.of(LATE_END)))
                .videoEnd(Optional.of(VIDEO_END))
                .probe(defaultProbeBuilder().duration(LATE_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(session.getReplacementAudioTracks()).isEmpty();
  }

  // A direct-play stream session sends every audio track of the file (ADR 0045).
  @Test
  @DisplayName("Should list no replacement audio track when the stream session plays directly")
  void shouldListNoReplacementAudioTrackWhenTheStreamSessionPlaysDirectly() {
    StreamSession directPlay = directPlaySessionBuilder().transcodeDecision(null).build();

    assertThat(directPlay.getReplacementAudioTracks()).isEmpty();
  }

  private static StreamInfo.StreamInfoBuilder track(String language) {
    return english("ac3", SURROUND).language(Optional.of(language));
  }

  private static StreamInfo.StreamInfoBuilder untagged() {
    return english("ac3", SURROUND).language(Optional.empty());
  }
}
