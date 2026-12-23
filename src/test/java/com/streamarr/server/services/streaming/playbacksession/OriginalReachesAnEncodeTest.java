package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.MediaEntityFixture.buildMatchedMediaFile;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.DolbyVisionConversionFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Every way in which a playback session on Original reaches an encode (ADR 0052). */
@Tag("UnitTest")
@DisplayName("Original Reaches An Encode Tests")
class OriginalReachesAnEncodeTest {

  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final Duration VIDEO_END = Duration.ofSeconds(100);
  private static final int ENGLISH_AUDIO = 0;
  private static final int FRENCH_AUDIO = 1;
  private static final int TEXT_TRACK = 0;
  private static final String VARIANT = "default";

  // English and French audio at indexes 1 and 2, then a text track.
  private static final MediaProbe PROBE =
      defaultProbeBuilder()
          .duration(Duration.ofSeconds(130))
          .streams(
              List.of(
                  audioStreamBuilder("ac3").index(1).language(Optional.of("eng")).build(),
                  audioStreamBuilder("ac3").index(2).language(Optional.of("fre")).build(),
                  StreamInfo.builder()
                      .index(3)
                      .codecType("subtitle")
                      .codec(Optional.of("subrip"))
                      .language(Optional.of("eng"))
                      .build()))
          .build();
  private static final SubtitleRendition ENGLISH_TEXT =
      SubtitleRendition.builder()
          .trackNumber(0)
          .position(TEXT_TRACK)
          .name(new RenditionName("English", Set.of()))
          .languageTag(Optional.empty())
          .build();

  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  // A failed direct play, its copy and the encode spend three format attempts.
  private final PlaybackSessionService playback =
      playbackServiceBuilder(streams).maximumFormatAttempts(3).build();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private StreamSessionSubtitles stored = StreamSessionSubtitles.none();
  private final SubtitleTrackSwitcher switcher =
      new SubtitleTrackSwitcher(
          playback, new ReplacementSubtitleTracks((_, _) -> stored, mediaFiles));
  private final Queue<Output> beforeTheEncode = new ArrayDeque<>();
  private StartPlaybackSessionCommand start;
  private PlaybackSessionSnapshot started;

  @ParameterizedTest(name = "{0}")
  @EnumSource
  @DisplayName("Should play Auto and name the format change when Original reaches an encode")
  void shouldPlayAutoAndNameTheFormatChangeWhenOriginalReachesAnEncode(Way way) {
    startOnOriginal(way.beforeTheEncode);

    way.reach.accept(this);

    var snapshot = playback.access(playbackRequest(started, start)).orElseThrow();
    assertThat(encodes(snapshot.currentFormatAttempt()))
        .as("the current stream session encodes")
        .isTrue();
    assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(snapshot.formatChange()).contains(way.formatChange);
  }

  // The stream sessions before the encode play the row's outputs in turn, and every later one
  // encodes.
  enum Way {
    THE_FIRST_STREAM_SESSION_ENCODES(List.of(), PlaybackFormatChange.STARTED_WITH_ENCODE, _ -> {}),
    A_FAILED_DIRECT_PLAY(
        List.of(Output.DIRECT_PLAY),
        PlaybackFormatChange.DIRECT_PLAY_FAILED,
        OriginalReachesAnEncodeTest::reportAFormatError),
    A_FAILED_COPY(
        List.of(Output.COPY),
        PlaybackFormatChange.COPY_FAILED,
        OriginalReachesAnEncodeTest::failTheCopy),
    A_FAILED_DOLBY_VISION_COPY(
        List.of(Output.DOLBY_VISION_COPY),
        PlaybackFormatChange.COPY_FAILED,
        OriginalReachesAnEncodeTest::failTheDolbyVisionConversion),
    AN_AUDIO_TRACK_SWITCH(
        List.of(Output.COPY),
        PlaybackFormatChange.AUDIO_TRACK_SWITCHED,
        OriginalReachesAnEncodeTest::switchTheAudioTrack),
    A_SUBTITLE_TRACK_SWITCH(
        List.of(Output.COPY),
        PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED,
        OriginalReachesAnEncodeTest::switchTheSubtitleTrack),
    A_RETURN_TO_THE_EARLIER_TRACK(
        List.of(Output.COPY, Output.COPY),
        PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED,
        test -> {
          test.switchTheSubtitleTrack();
          test.failTheSwitchsStreamSessionBeforeItsFirstSegment();
        }),
    COPIED_STREAMS_WITHOUT_SAMPLES(
        List.of(Output.COPY),
        PlaybackFormatChange.COPY_FAILED,
        OriginalReachesAnEncodeTest::reportCopiedAudioWithoutSamples),
    COPIED_STREAMS_WITHOUT_SAMPLES_AFTER_A_FAILED_DIRECT_PLAY(
        List.of(Output.DIRECT_PLAY, Output.COPY),
        PlaybackFormatChange.COPY_FAILED,
        test -> {
          test.reportAFormatError();
          test.reportCopiedAudioWithoutSamples();
        });

    private final List<Output> beforeTheEncode;
    private final PlaybackFormatChange formatChange;
    private final Consumer<OriginalReachesAnEncodeTest> reach;

    Way(
        List<Output> beforeTheEncode,
        PlaybackFormatChange formatChange,
        Consumer<OriginalReachesAnEncodeTest> reach) {
      this.beforeTheEncode = beforeTheEncode;
      this.formatChange = formatChange;
      this.reach = reach;
    }
  }

  enum Output {
    DIRECT_PLAY,
    COPY,
    DOLBY_VISION_COPY,
    ENCODE
  }

  private void startOnOriginal(List<Output> outputs) {
    beforeTheEncode.addAll(outputs);
    streams.shapeSessionsByCommand(this::shaped);
    start =
        startPlaybackBuilder()
            .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
            .build();
    var file = buildMatchedMediaFile(UUID.randomUUID());
    file.setId(start.mediaFileId());
    mediaFiles.save(file);
    started = acceptedPlayback(playback.start(start));
  }

  private void reportAFormatError() {
    playback.reportFormatFailure(
        ReportPlaybackFormatFailureCommand.builder()
            .playbackSessionId(started.playbackSessionId())
            .streamSessionId(currentFormatAttempt().streamSessionId())
            .identity(start.identity())
            .reason(PlaybackFormatFailure.DECODE_ERROR)
            .build());
  }

  private void failTheCopy() {
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            currentFormatAttempt().registration(), UUID.randomUUID(), VARIANT));
  }

  private void failTheDolbyVisionConversion() {
    playback.onDolbyVisionConversionFailed(
        new DolbyVisionConversionFailedEvent(
            currentFormatAttempt().registration(), UUID.randomUUID(), VARIANT));
  }

  private void switchTheAudioTrack() {
    playback.switchAudioTrack(
        SwitchPlaybackAudioTrackCommand.builder()
            .playbackSessionId(started.playbackSessionId())
            .streamSessionId(currentFormatAttempt().streamSessionId())
            .identity(start.identity())
            .audioTrackPosition(FRENCH_AUDIO)
            .position(VIEWER_POSITION)
            .build());
  }

  private void switchTheSubtitleTrack() {
    stored = StreamSessionSubtitles.of(UUID.randomUUID(), List.of(ENGLISH_TEXT));
    switcher.switchSubtitleTrack(
        SwitchPlaybackSubtitleTrackCommand.builder()
            .playbackSessionId(started.playbackSessionId())
            .streamSessionId(currentFormatAttempt().streamSessionId())
            .identity(start.identity())
            .subtitleTrackPosition(OptionalInt.of(TEXT_TRACK))
            .position(VIEWER_POSITION)
            .build());
  }

  private void failTheSwitchsStreamSessionBeforeItsFirstSegment() {
    playback.onTerminalTranscodeFailure(
        TerminalTranscodeFailureEvent.builder()
            .registration(currentFormatAttempt().registration())
            .jobAttemptId(UUID.randomUUID())
            .variantLabel(VARIANT)
            .failure(TranscodeFailure.INVALID_SPECIFICATION)
            .build());
  }

  // A stream session copies its audio track's stream, the track's position plus one.
  private void reportCopiedAudioWithoutSamples() {
    playback.onCopiedStreamsWithoutSamples(
        CopiedStreamsWithoutSamplesEvent.builder()
            .registration(currentFormatAttempt().registration())
            .jobAttemptId(UUID.randomUUID())
            .variantLabel(VARIANT)
            .streamIndexes(Set.of(ENGLISH_AUDIO + 1))
            .namesCopiedVideoOrMultiplexedTrack(false)
            .build());
  }

  private PlaybackFormatAttempt currentFormatAttempt() {
    return playback.access(playbackRequest(started, start)).orElseThrow().currentFormatAttempt();
  }

  private static boolean encodes(PlaybackFormatAttempt attempt) {
    return attempt instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getDelivery() == StreamDelivery.HLS
        && !session.getTranscodeDecision().transcodeMode().copiesVideo();
  }

  private StreamSession.StreamSessionBuilder shaped(
      CreateStreamSessionCommand command, StreamSession.StreamSessionBuilder session) {
    var output = Optional.ofNullable(beforeTheEncode.poll()).orElse(Output.ENCODE);
    var audio = command.audioTrackPosition().orElse(ENGLISH_AUDIO);
    if (output == Output.DIRECT_PLAY) {
      return session
          .mediaProbe(PROBE)
          .delivery(StreamDelivery.DIRECT_PLAY)
          .sourceContainer(SourceContainer.MATROSKA)
          .directPlayAudioTrackPosition(OptionalInt.of(audio));
    }

    var decision = decisionOf(output);
    return session
        .mediaProbe(PROBE.withSessionAudioTrackAt(audio))
        .subtitles(stored)
        .fixedMediaEnd(command.fixedMediaEnd().or(() -> Optional.of(VIDEO_END)))
        .transcodeDecision(decision.toBuilder().audioDelivery(renditions(decision, audio)).build());
  }

  private static TranscodeDecision decisionOf(Output output) {
    return switch (output) {
      case DIRECT_PLAY, COPY -> remuxDecisionBuilder().build();
      case DOLBY_VISION_COPY -> keepingDolbyVision();
      case ENCODE -> fullTranscodeDecision("h264");
    };
  }

  // A profile 8.1 copy keeps Dolby Vision on its PQ base.
  private static TranscodeDecision keepingDolbyVision() {
    var range =
        new VideoDynamicRange(
            CompatibleBase.PQ,
            Presence.ABSENT,
            new DolbyVision.Present(Optional.empty(), Presence.PRESENT));
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .streamIndex(0)
            .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
            .dynamicRange(range)
            .build();
    return remuxDecisionBuilder()
        .videoSource(Optional.of(facts))
        .videoDolbyVisionOutput(
            Optional.of(new DolbyVisionOutput(DolbyVisionProfile.PROFILE_8_1, 6)))
        .build();
  }

  // The stream session plays the chosen audio track as its default rendition and lists the other
  // as a replacement audio track (ADR 0043).
  private static SessionAudioDelivery renditions(TranscodeDecision decision, int audio) {
    var played = audio + 1;
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(played)
        .renditions(List.of(new AudioRendition(played, decision.audioDecision())))
        .replacementAudioTrackStreamIndexes(List.of(3 - played))
        .build();
  }
}
