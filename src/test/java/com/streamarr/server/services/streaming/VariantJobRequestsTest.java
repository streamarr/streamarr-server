package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.copySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.VideoPlaybackFactsFixture.sdrH264FactsBuilder;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.ExactSegmentStarts;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.playlist.MediaSegmentTimelines;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Variant Job Request Tests")
class VariantJobRequestsTest {

  private final StreamingProperties properties =
      StreamingProperties.builder().targetSegmentDuration(Duration.ofSeconds(6)).build();
  private final VariantJobRequests requests =
      new VariantJobRequests(session -> MediaSegmentTimelines.of(session, properties));

  @Test
  @DisplayName("Should keep the advertised end when the video ends before the last segment")
  void shouldKeepTheAdvertisedEndWhenTheVideoEndsBeforeTheLastSegment() {
    var probe =
        defaultProbeBuilder()
            .streams(List.of(StreamInfo.builder().index(0).codecType("video").build()))
            .scannedEndTimes(Map.of(0, Duration.ofSeconds(5)))
            .build();
    var session =
        defaultLadderSessionBuilder()
            .mediaProbe(probe)
            .fixedMediaEnd(Optional.of(Duration.ofSeconds(13)))
            .variantEncoders(Map.of("480p", new VariantEncoder(libx264(), EncoderPreset.FAST)))
            .build();

    var job = requests.create(session, "480p", 1);

    assertThat(job.startSequenceNumber()).isOne();
    assertThat(job.pinnedEncoder()).contains(libx264());
    assertThat(job.encoderPreset()).contains(EncoderPreset.FAST);
    assertThat(job.keyframeSeekPosition()).contains(Duration.ofSeconds(4));
    assertThat(job.readFromLastKeyframePresentingAtOrBefore()).contains(Duration.ofMillis(5500));
    assertThat(job.videoEnd()).contains(Duration.ofSeconds(5));
    assertThat(job.mediaSegmentCount()).isEqualTo(2);
    assertThat(job.exactSegmentStarts())
        .contains(new ExactSegmentStarts(List.of(0L, 6L), new Fraction(1, 1)));
    assertThat(job.advertisedEnd()).contains(Duration.ofSeconds(13));
  }

  @Test
  @DisplayName("Should create a fresh job with the same output when retrying the same segment")
  void shouldCreateAFreshJobWithTheSameOutputWhenRetryingTheSameSegment() {
    var chosen = new VariantEncoder(libx264(), EncoderPreset.SLOWER);
    var session = defaultLadderSessionBuilder().variantEncoders(Map.of("720p", chosen)).build();

    var first = requests.create(session, "720p", 0);
    var retry = requests.create(session, "720p", 0);

    assertThat(retry.attemptId()).isNotEqualTo(first.attemptId());
    assertThat(List.of(first, retry))
        .allSatisfy(
            job -> {
              assertThat(job.width()).isEqualTo(1280);
              assertThat(job.height()).isEqualTo(720);
              assertThat(job.bitrate()).isEqualTo(3_000_000L);
              assertThat(job.outputFrameRate()).contains(new Fraction(24, 1));
              assertThat(job.pinnedEncoder()).contains(chosen.encoder());
              assertThat(job.encoderPreset()).contains(EncoderPreset.SLOWER);
              assertThat(job.videoEnd()).isEmpty();
            });
  }

  @Test
  @DisplayName(
      "Should list scanned audio ends once in stream order when the default is a later rendition")
  void shouldListScannedAudioEndsOnceInStreamOrderWhenTheDefaultIsALaterRendition() {
    var decision = fullTranscodeDecision("h264");
    var audio = decision.audioDecision();
    var delivery =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(4)
            .renditions(
                List.of(
                    new AudioRendition(1, audio),
                    new AudioRendition(3, audio),
                    new AudioRendition(4, audio)))
            .replacementAudioTrackStreamIndexes(List.of())
            .build();
    var scannedEnds =
        Map.of(1, Duration.ofSeconds(9), 2, Duration.ofSeconds(12), 4, Duration.ofSeconds(7));
    var session =
        defaultLadderSessionBuilder()
            .transcodeDecision(
                decision.toBuilder()
                    .audioStreamIndex(OptionalInt.of(4))
                    .audioDelivery(delivery)
                    .build())
            .mediaProbe(defaultProbeBuilder().scannedEndTimes(scannedEnds).build())
            .build();

    var job = requests.create(session, "480p", 0);

    assertThat(job.audioStreamEnds())
        .containsExactly(
            new SourceStreamEnd(1, Duration.ofSeconds(9)),
            new SourceStreamEnd(4, Duration.ofSeconds(7)));
  }

  @Test
  @DisplayName(
      "Should use displayed geometry and source keyframe ticks when copying a rotated video")
  void shouldUseDisplayedGeometryAndSourceKeyframeTicksWhenCopyingARotatedVideo() {
    var video = sdrH264FactsBuilder().streamIndex(0).rotationDegrees(OptionalInt.of(-90)).build();
    var probe =
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(13))
            .videoPlaybackFacts(Optional.of(video))
            .build();
    var session = copySessionBuilder(probe).build();

    var job = requests.create(session, StreamSession.defaultVariant(), 1);

    assertThat(job.width()).isEqualTo(1080);
    assertThat(job.height()).isEqualTo(1920);
    assertThat(job.bitrate()).isEqualTo(5_000_000L);
    assertThat(job.outputFrameRate()).isEmpty();
    assertThat(job.pinnedEncoder()).isEmpty();
    assertThat(job.encoderPreset()).isEmpty();
    assertThat(job.keyframeSeekPosition()).contains(Duration.ofSeconds(6));
    assertThat(job.readFromLastKeyframePresentingAtOrBefore()).isEmpty();
    assertThat(job.exactSegmentStarts())
        .contains(new ExactSegmentStarts(List.of(0L, 6000L), new Fraction(1, 1000)));
  }

  @Test
  @DisplayName("Should refuse the job when the copy has no usable timeline")
  void shouldRefuseTheJobWhenTheCopyHasNoUsableTimeline() {
    var probe = defaultProbeBuilder().keyframes(new KeyframeKnowledge.NotReported()).build();
    var session = copySessionBuilder(probe).build();
    var label = StreamSession.defaultVariant();

    assertThatThrownBy(() -> requests.create(session, label, 0))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  @DisplayName("Should omit the advertised end when the timeline contains no segments")
  void shouldOmitTheAdvertisedEndWhenTheTimelineContainsNoSegments() {
    var session = defaultLadderSessionBuilder().fixedMediaEnd(Optional.of(Duration.ZERO)).build();

    var job = requests.create(session, "480p", 0);

    assertThat(job.mediaSegmentCount()).isZero();
    assertThat(job.advertisedEnd()).isEmpty();
  }
}
