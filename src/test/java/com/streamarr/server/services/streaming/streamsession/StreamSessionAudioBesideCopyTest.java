package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcMain10OnlyDeclarationBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.wideUhdHevcProbe;
import static com.streamarr.server.fixtures.StreamSessionFixture.autoOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.HlsPlaylistLines.averageBandwidths;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.KeyframeIntervalCounts;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamMeasurementSource;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamMeasurementFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Audio Beside Copy Tests")
class StreamSessionAudioBesideCopyTest {

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final StreamSessionService service = rig.service();

  // Original copies the H.264 video whatever the viewer's limits, and the server keeps a copied
  // 640 kb/s AC-3 5.1 track beside that copy.
  @Test
  @DisplayName(
      "Should keep a copied audio track when Original copies the video under a low maximum bitrate")
  void shouldKeepACopiedAudioTrackWhenOriginalCopiesTheVideoUnderALowMaximumBitrate() {
    var probe = defaultProbeBuilder().build();
    var streams =
        List.of(
            ProbeFixture.videoStreamBuilder(probe).build(),
            ProbeFixture.audioStreamBuilder("ac3")
                .index(1)
                .channels(OptionalInt.of(6))
                .bitrate(OptionalLong.of(640_000L))
                .build());
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(defaultProbeBuilder().streams(streams).build()));
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build()))
            .build();
    var options =
        StreamingOptions.builder().quality(VideoQuality.ORIGINAL).maxBitrate(1_000_000).build();

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .options(options)
                    .capabilityDeclaration(declaration)
                    .build()));

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, "ac3", 6, 640_000L);
  }

  // Original copies the H.264 video whatever the viewer's limits, and the server keeps the audio
  // beside that copy.
  @Test
  @DisplayName(
      "Should keep the session's audio when Original copies the video under a low maximum bitrate")
  void shouldKeepTheSessionsAudioWhenOriginalCopiesTheVideoUnderALowMaximumBitrate() {
    var options =
        StreamingOptions.builder().quality(VideoQuality.ORIGINAL).maxBitrate(1_000_000).build();

    var session = createDtsSession(defaultProbeBuilder(), 8, options);

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, 768_000L);
  }

  // ADR 0050: a copy costs its own video bitrate plus the stream session's audio bitrate, here a
  // 768 kb/s E-AC-3 5.1 encode of a 450 kb/s 7.1 Opus track. The source's 5 Mb/s holds 4.5 Mb/s of
  // video. Original, Auto and a fixed quality whose box holds the source each copy the video.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"ORIGINAL", "AUTO", "FULL_HD_1080P"})
  @DisplayName(
      "Should advertise the copied video's bitrate plus the encoded audio's bitrate when the"
          + " session copies the video and encodes the audio")
  void
      shouldAdvertiseTheCopiedVideosBitratePlusTheEncodedAudiosBitrateWhenTheSessionCopiesTheVideoAndEncodesTheAudio(
          VideoQuality quality) {
    var session = createCopySessionWithSurroundOpus(quality, OptionalLong.of(4_500_000L));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(768_000L);
    assertThat(playlist).contains("BANDWIDTH=6321600,AVERAGE-BANDWIDTH=5268000,");
  }

  // A known container bitrate holds the copied video and every other track, so counting all of the
  // source's 5 Mb/s as video never falls below the video's own bitrate.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"ORIGINAL", "AUTO", "FULL_HD_1080P"})
  @DisplayName(
      "Should count the container bitrate as the copied video's bitrate when the session copies"
          + " the video and the probe does not know the video stream's bitrate")
  void
      shouldCountTheContainerBitrateAsTheCopiedVideosBitrateWhenTheSessionCopiesTheVideoAndTheProbeDoesNotKnowTheVideoStreamsBitrate(
          VideoQuality quality) {
    var session = createCopySessionWithSurroundOpus(quality, OptionalLong.empty());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(768_000L);
    assertThat(playlist).contains("BANDWIDTH=6921600,AVERAGE-BANDWIDTH=5768000,");
  }

  // A copied track whose bitrate the probe does not know takes a nominal 128 kb/s, far below a
  // stereo FLAC track's rate. The 2.2 Mb/s source holds 1 Mb/s of video and that track.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"ORIGINAL", "AUTO", "FULL_HD_1080P"})
  @DisplayName(
      "Should advertise at least the container bitrate when the session copies the video and an"
          + " audio track whose bitrate the probe does not know")
  void
      shouldAdvertiseAtLeastTheContainerBitrateWhenTheSessionCopiesTheVideoAndAnAudioTrackWhoseBitrateTheProbeDoesNotKnow(
          VideoQuality quality) {
    var probe = defaultProbeBuilder().bitrate(2_200_000L);
    var streams =
        List.of(
            ProbeFixture.videoStreamBuilder(probe.build())
                .bitrate(OptionalLong.of(1_000_000L))
                .build(),
            ProbeFixture.audioStreamBuilder("flac").index(1).channels(OptionalInt.of(2)).build());
    probeResults.setDefaultOutcome(ProbeFixture.completeProbe(probe.streams(streams).build()));
    var declaration =
        defaultDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().build(), audioEntryBuilder(AudioCodec.FLAC).build()))
            .build();

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .options(StreamingOptions.builder().quality(quality).build())
                    .capabilityDeclaration(declaration)
                    .build()));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(128_000L);
    assertThat(playlist).contains("BANDWIDTH=2640000,AVERAGE-BANDWIDTH=2200000,");
  }

  // ADR 0050: a copy of 4.5 Mb/s video beside 768 kb/s E-AC-3 5.1 costs 5,268 kb/s, so it fits a
  // maximum of exactly that much beside the session's audio.
  @Test
  @DisplayName(
      "Should keep the session's audio beside a video copy when the copy's cost equals the maximum"
          + " bitrate")
  void shouldKeepTheSessionsAudioBesideAVideoCopyWhenTheCopysCostEqualsTheMaximumBitrate() {
    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource().options(autoOptions().maxBitrate(5_268_000).build()).build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, 768_000L);
    assertDeliversTheSessionsAudioWithinTheMaximumBitrate(session, 5_268_000);
  }

  // ADR 0054: 2,700,000,000 measured video bytes over 2 hours, 2,880,000 bytes of segment framing
  // and 3,676,816 for E-AC-3's 225,001 frames at 48 kHz average 3,007,286 b/s, 3,775,286 with the
  // 768 kb/s E-AC-3: far below the 4.5 Mb/s probed video that no audio step fits beside.
  @Test
  @DisplayName(
      "Should copy the video beside the session's audio when the copy's measured average equals the"
          + " maximum bitrate")
  void
      shouldCopyTheVideoBesideTheSessionsAudioWhenTheCopysMeasuredAverageEqualsTheMaximumBitrate() {
    var measurement =
        new StreamMeasurements(
            StreamMeasurementSource.SAMPLE_TABLE,
            List.of(
                StreamMeasurementFixture.measuredStreamBuilder(0, 2_700_000_000L)
                    .packetCount(172_800)
                    .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(172_800))
                    .measuredDuration(7_200_000)
                    .build()));

    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource()
                .options(autoOptions().maxBitrate(3_775_286).build())
                .streamMeasurements(Optional.of(measurement))
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, 768_000L);
    assertThat(
            new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                .generateMultivariantPlaylist(session, "t"))
        .contains("AVERAGE-BANDWIDTH=3775286,");
  }

  // ADR 0050: under a maximum below the copy's 5,268 kb/s the audio steps down first, so the video
  // copy keeps the source's full quality. Each maximum is at or above the copy's cost beside its
  // step and below its cost beside the step above.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsAndTheFirstAudioStepBesideAVideoCopy")
  @DisplayName(
      "Should take the first audio step at which a video copy fits when the session's audio leaves"
          + " the copy over the maximum bitrate")
  void
      shouldTakeTheFirstAudioStepAtWhichAVideoCopyFitsWhenTheSessionsAudioLeavesTheCopyOverTheMaximumBitrate(
          StepBesideCopy expected) {
    var options =
        StreamingOptions.builder()
            .quality(expected.quality())
            .maxBitrate(expected.maxBitrate())
            .build();

    var session = createCopySessionWithSurroundOpus(surroundOpusSource().options(options).build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly(expected.codec(), expected.channels(), expected.bitrate());
    assertDeliversTheSessionsAudioWithinTheMaximumBitrate(session, expected.maxBitrate());
  }

  private static Stream<StepBesideCopy> maximumsAndTheFirstAudioStepBesideAVideoCopy() {
    var eac351 = StepBesideCopy.builder().quality(VideoQuality.AUTO).codec("eac3").channels(6);
    var aacStereo = StepBesideCopy.builder().quality(VideoQuality.AUTO).codec("aac").channels(2);
    return Stream.of(
        eac351.maxBitrate(5_267_999).bitrate(640_000L).build(),
        eac351.maxBitrate(4_950_000).bitrate(448_000L).build(),
        eac351.maxBitrate(4_884_000).bitrate(384_000L).build(),
        aacStereo.maxBitrate(4_628_000).bitrate(128_000L).build(),
        aacStereo.maxBitrate(4_596_000).bitrate(96_000L).build(),
        StepBesideCopy.builder()
            .quality(VideoQuality.FULL_HD_1080P)
            .maxBitrate(4_950_000)
            .codec("eac3")
            .channels(6)
            .bitrate(448_000L)
            .build());
  }

  @Builder
  private record StepBesideCopy(
      VideoQuality quality, int maxBitrate, String codec, int channels, long bitrate) {}

  // At 4,595,999 kb/s even 96 kb/s AAC stereo leaves the 4.5 Mb/s copy over the maximum, so the
  // video is encoded, taking its audio step by its own rule (ADR 0050): E-AC-3 5.1 at 768 kb/s
  // leaves room for 360p, and under 1,400 kb/s the 360p tier's 800 kb/s fits only beside 448 kb/s.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsBelowTheCopyBesideEveryAudioStep")
  @DisplayName(
      "Should encode the video beside the encode's own audio step when no audio step fits beside a"
          + " video copy")
  void shouldEncodeTheVideoBesideTheEncodesOwnAudioStepWhenNoAudioStepFitsBesideAVideoCopy(
      EncodeBesideStep expected) {
    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource()
                .options(autoOptions().maxBitrate(expected.maxBitrate()).build())
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.FULL_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, expected.bitrate());
    assertDeliversTheSessionsAudioWithinTheMaximumBitrate(session, expected.maxBitrate());
  }

  private static Stream<EncodeBesideStep> maximumsBelowTheCopyBesideEveryAudioStep() {
    return Stream.of(
        EncodeBesideStep.builder().maxBitrate(4_595_999).bitrate(768_000L).build(),
        EncodeBesideStep.builder().maxBitrate(1_400_000).bitrate(448_000L).build());
  }

  @Builder
  private record EncodeBesideStep(int maxBitrate, long bitrate) {}

  // Every job that the worker starts carries the session's audio, and every variant that the
  // multivariant playlist advertises costs at most the maximum bitrate.
  private void assertDeliversTheSessionsAudioWithinTheMaximumBitrate(
      StreamSession session, int maxBitrate) {
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(request ->
            assertThat(request.transcodeDecision().audioDecision())
                .isEqualTo(session.getTranscodeDecision().audioDecision()));
    assertThat(averageBandwidths(playlist))
        .isNotEmpty()
        .allSatisfy(bandwidth -> assertThat(bandwidth).isLessThanOrEqualTo(maxBitrate));
  }

  // The probe knows the 4.5 Mb/s copied video's bitrate but not the container's, so the copy still
  // costs the video plus E-AC-3 5.1, and under 5 Mb/s it takes 448 kb/s.
  @Test
  @DisplayName(
      "Should lower the audio beside a copy whose video bitrate the probe knows when the probe does"
          + " not know the container bitrate")
  void
      shouldLowerTheAudioBesideACopyWhoseVideoBitrateTheProbeKnowsWhenTheProbeDoesNotKnowTheContainerBitrate() {
    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource()
                .options(autoOptions().maxBitrate(5_000_000).build())
                .containerBitrate(0L)
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(448_000L);
  }

  // ADR 0050: a copy whose video bitrate and container bitrate are both unknown passes the bitrate
  // check, so the copied stereo AAC track stays a copy under a maximum below its own 128 kb/s.
  @Test
  @DisplayName(
      "Should keep the copied audio track beside a copy when the probe knows neither the copied"
          + " video's bitrate nor the container bitrate")
  void
      shouldKeepTheCopiedAudioTrackBesideACopyWhenTheProbeKnowsNeitherTheCopiedVideosBitrateNorTheContainerBitrate() {
    probeResults.setDefaultProbe(defaultProbeBuilder().bitrate(0L).build());

    var session =
        createSession(
            seedMediaFile().getId(), UUID.randomUUID(), autoOptions().maxBitrate(100_000).build());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, 128_000L);
  }

  // ADR 0050: the 1920×1080 source has no usable frame rate, so it copies over the fixed 720p's
  // box. Beside that copy the server still takes the first audio step that fits: the copy of
  // 4.5 Mb/s video fits 5 Mb/s beside E-AC-3 5.1 at 448 kb/s.
  @Test
  @DisplayName(
      "Should take the first audio step at which a copy fits when a source without a usable frame"
          + " rate copies over the fixed quality's picture box")
  void
      shouldTakeTheFirstAudioStepAtWhichACopyFitsWhenASourceWithoutAUsableFrameRateCopiesOverTheFixedQualitysPictureBox() {
    var options =
        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).maxBitrate(5_000_000).build();

    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource().options(options).framerate(OptionalDouble.empty()).build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, 448_000L);
  }

  // A Matroska source names no bitrate for its 5 Mb/s video stream. Encoded 768 kb/s E-AC-3 5.1
  // adds its bitrate to the container bitrate, which also holds the source's own audio tracks, so
  // under 5,500 kb/s the copy takes 448 kb/s.
  @Test
  @DisplayName(
      "Should lower encoded audio beside a copy whose video bitrate the probe does not know when the"
          + " container bitrate plus the audio exceeds the maximum bitrate")
  void
      shouldLowerEncodedAudioBesideACopyWhoseVideoBitrateTheProbeDoesNotKnowWhenTheContainerBitratePlusTheAudioExceedsTheMaximumBitrate() {
    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource()
                .options(autoOptions().maxBitrate(5_500_000).build())
                .videoBitrate(OptionalLong.empty())
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(448_000L);
  }

  // The container bitrate of a Matroska source holds the copied stereo AAC track, so a copy costs
  // its 5 Mb/s alone and fits a 5 Mb/s maximum without changing the audio.
  @Test
  @DisplayName(
      "Should keep the copied audio track beside a copy whose video bitrate the probe does not know"
          + " when the container bitrate equals the maximum bitrate")
  void
      shouldKeepTheCopiedAudioTrackBesideACopyWhoseVideoBitrateTheProbeDoesNotKnowWhenTheContainerBitrateEqualsTheMaximumBitrate() {
    var session =
        createCopySessionWithCopiedStereoAac(
            autoOptions().maxBitrate(5_000_000).build(), OptionalLong.of(192_000L));

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision().mode()).isEqualTo(AudioMode.COPY);
  }

  // No encoded audio step lowers a cost that the container bitrate alone sets, so one bit/s below
  // the 5 Mb/s container bitrate the video is encoded beside the copied track.
  @Test
  @DisplayName(
      "Should encode the video beside the copied audio track when the container bitrate of a copy"
          + " whose video bitrate the probe does not know exceeds the maximum bitrate")
  void
      shouldEncodeTheVideoBesideTheCopiedAudioTrackWhenTheContainerBitrateOfACopyWhoseVideoBitrateTheProbeDoesNotKnowExceedsTheMaximumBitrate() {
    var session =
        createCopySessionWithCopiedStereoAac(
            autoOptions().maxBitrate(4_999_999).build(), OptionalLong.of(192_000L));

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().mode()).isEqualTo(AudioMode.COPY);
  }

  // A Matroska source names no bitrate for its video stream, so its 5 Mb/s container bitrate stands
  // in for the copied video. That rate already holds the copied stereo AAC track, so the copy costs
  // the container bitrate alone, whether the probe knows the track's 192 kb/s or not.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiedStereoAacTracksBesideACopyOfUnknownVideoBitrate")
  @DisplayName(
      "Should advertise the container bitrate alone when the session copies an audio track that the"
          + " container bitrate holds and the probe knows no bitrate for the copied video")
  void
      shouldAdvertiseTheContainerBitrateAloneWhenTheSessionCopiesAnAudioTrackThatTheContainerBitrateHoldsAndTheProbeKnowsNoBitrateForTheCopiedVideo(
          CopiedTrackBesideCopy copied) {
    var session =
        createCopySessionWithCopiedStereoAac(
            StreamingOptions.builder().quality(copied.quality()).build(), copied.audioBitrate());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(playlist).contains("BANDWIDTH=6000000,AVERAGE-BANDWIDTH=5000000,");
  }

  private static Stream<CopiedTrackBesideCopy>
      copiedStereoAacTracksBesideACopyOfUnknownVideoBitrate() {
    return Stream.of(VideoQuality.ORIGINAL, VideoQuality.AUTO)
        .flatMap(quality ->
            Stream.of(OptionalLong.of(192_000L), OptionalLong.empty())
                .map(audioBitrate ->
                    CopiedTrackBesideCopy.builder()
                        .quality(quality)
                        .audioBitrate(audioBitrate)
                        .build()));
  }

  @Builder
  private record CopiedTrackBesideCopy(VideoQuality quality, OptionalLong audioBitrate) {}

  // A copy of 4.5 Mb/s video beside a copied 384 kb/s AAC 5.1 track costs 4,884 kb/s, so it fits a
  // maximum of exactly that much with the track still copied.
  @Test
  @DisplayName(
      "Should keep a copied surround track beside a video copy when the copy's cost equals the"
          + " maximum bitrate")
  void shouldKeepACopiedSurroundTrackBesideAVideoCopyWhenTheCopysCostEqualsTheMaximumBitrate() {
    var session = createCopySessionWithCopiedAac51(4_884_000);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, "aac", 6, 384_000L);
  }

  // The player declares E-AC-3 5.1, so the server would encode the track as E-AC-3, but the copied
  // codec's own 320 kb/s 5.1 step comes first and keeps surround beside the video copy. Below
  // 4,820 kb/s, the copy of 4.5 Mb/s video beside that step, the copy takes AAC stereo.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsBelowTheCopyBesideACopiedAac51Track")
  @DisplayName(
      "Should keep surround in the copied codec beside a video copy when the copied audio leaves"
          + " the copy over the maximum bitrate")
  void
      shouldKeepSurroundInTheCopiedCodecBesideAVideoCopyWhenTheCopiedAudioLeavesTheCopyOverTheMaximumBitrate(
          CopiedAac51Step expected) {
    var session = createCopySessionWithCopiedAac51(expected.maxBitrate());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.TRANSCODE, "aac", expected.channels(), expected.bitrate());
  }

  private static Stream<CopiedAac51Step> maximumsBelowTheCopyBesideACopiedAac51Track() {
    return Stream.of(
        CopiedAac51Step.builder().maxBitrate(4_883_999).channels(6).bitrate(320_000L).build(),
        CopiedAac51Step.builder().maxBitrate(4_819_999).channels(2).bitrate(128_000L).build());
  }

  @Builder
  private record CopiedAac51Step(int maxBitrate, int channels, long bitrate) {}

  // A 5 Mb/s source of 4.5 Mb/s video beside a copyable 384 kb/s AAC 5.1 track, for a player that
  // declares AAC 5.1 and E-AC-3 5.1.
  private StreamSession createCopySessionWithCopiedAac51(int maxBitrate) {
    var probe = defaultProbeBuilder().bitrate(5_000_000L);
    var streams =
        List.of(
            ProbeFixture.videoStreamBuilder(probe.build())
                .bitrate(OptionalLong.of(4_500_000L))
                .build(),
            ProbeFixture.audioStreamBuilder("aac")
                .index(1)
                .channels(OptionalInt.of(6))
                .bitrate(OptionalLong.of(384_000L))
                .build());
    probeResults.setDefaultOutcome(ProbeFixture.completeProbe(probe.streams(streams).build()));
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().maxChannels(6).build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build()))
            .build();
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(autoOptions().maxBitrate(maxBitrate).build())
                .capabilityDeclaration(declaration)
                .build()));
  }

  // A 5 Mb/s source whose probe knows no bitrate for its video stream, beside a copyable stereo
  // AAC track.
  private StreamSession createCopySessionWithCopiedStereoAac(
      StreamingOptions options, OptionalLong audioBitrate) {
    var probe = defaultProbeBuilder().bitrate(5_000_000L);
    var streams =
        List.of(
            ProbeFixture.videoStreamBuilder(probe.build()).build(),
            ProbeFixture.audioStreamBuilder("aac")
                .index(1)
                .channels(OptionalInt.of(2))
                .bitrate(audioBitrate)
                .build());
    probeResults.setDefaultOutcome(ProbeFixture.completeProbe(probe.streams(streams).build()));
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(options)
                .build()));
  }

  private StreamSession createCopySessionWithSurroundOpus(
      VideoQuality quality, OptionalLong videoBitrate) {
    return createCopySessionWithSurroundOpus(
        surroundOpusSource()
            .options(StreamingOptions.builder().quality(quality).build())
            .videoBitrate(videoBitrate)
            .build());
  }

  // The declaration lists stereo AAC and 7.1 E-AC-3 but no Opus, so the session encodes the audio.
  private StreamSession createCopySessionWithSurroundOpus(SurroundOpusSource source) {
    var probe =
        defaultProbeBuilder().bitrate(source.containerBitrate()).framerate(source.framerate());
    var streams =
        List.of(
            ProbeFixture.videoStreamBuilder(probe.build()).bitrate(source.videoBitrate()).build(),
            ProbeFixture.audioStreamBuilder("opus")
                .index(1)
                .channels(OptionalInt.of(8))
                .bitrate(OptionalLong.of(450_000L))
                .build());
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbeBuilder(probe.streams(streams).build())
            .streamMeasurements(source.streamMeasurements())
            .build());
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(8).build()))
            .build();
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(source.options())
                .capabilityDeclaration(declaration)
                .build()));
  }

  // A 5 Mb/s source of 4.5 Mb/s video at 24 fps beside a 450 kb/s Opus 7.1 track, played in Auto.
  private static SurroundOpusSource.SurroundOpusSourceBuilder surroundOpusSource() {
    return SurroundOpusSource.builder()
        .options(autoOptions().build())
        .containerBitrate(5_000_000L)
        .videoBitrate(OptionalLong.of(4_500_000L))
        .framerate(OptionalDouble.of(24.0))
        .streamMeasurements(Optional.empty());
  }

  @Builder
  private record SurroundOpusSource(
      StreamingOptions options,
      long containerBitrate,
      OptionalLong videoBitrate,
      OptionalDouble framerate,
      Optional<StreamMeasurements> streamMeasurements) {}

  // ADR 0050: the 5 Mb/s source without a usable frame rate copies over a 1 Mb/s maximum, beside
  // which no audio step fits. A lower step would not bring the copy within the maximum, and would
  // turn the copied stereo AAC track into an encode, so the track stays a copy.
  @Test
  @DisplayName(
      "Should keep the session's audio beside a copy of a source without a usable frame rate when"
          + " no audio step fits the maximum bitrate")
  void
      shouldKeepTheSessionsAudioBesideACopyOfASourceWithoutAUsableFrameRateWhenNoAudioStepFitsTheMaximumBitrate() {
    probeResults.setDefaultProbe(defaultProbeBuilder().framerate(OptionalDouble.empty()).build());

    var session =
        createSession(
            seedMediaFile().getId(),
            UUID.randomUUID(),
            autoOptions().maxBitrate(1_000_000).build());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::codec, AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, "aac", 128_000L);
  }

  // The Auto picture maximum of 1080 lines refuses the 3840x1920 copy, and the declaration accepts
  // no encode of it. The 4.5 Mb/s video beside the copied 384 kb/s AAC 5.1 track costs 4,884 kb/s,
  // which fits a maximum of exactly that much.
  @Test
  @DisplayName(
      "Should keep the copied audio beside a copy over the viewer's picture limits when the copy's"
          + " cost equals the maximum bitrate")
  void
      shouldKeepTheCopiedAudioBesideACopyOverTheViewersPictureLimitsWhenTheCopysCostEqualsTheMaximumBitrate() {
    var session = createCopyOverThePictureLimitsWithAac51(4_884_000);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, 6, 384_000L);
    assertDeliversTheSessionsAudioWithinTheMaximumBitrate(session, 4_884_000);
  }

  // Under a maximum below the copy's 4,884 kb/s the audio steps down as beside a copy within the
  // viewer's limits (ADR 0050): AAC 5.1 at 320 kb/s fits down to 4,820 kb/s, and AAC stereo at
  // 128 kb/s below that.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsAndTheFirstAudioStepBesideACopyOverThePictureLimits")
  @DisplayName(
      "Should take the first audio step at which a copy over the viewer's picture limits fits the"
          + " maximum bitrate when the session's audio leaves it over the maximum")
  void
      shouldTakeTheFirstAudioStepAtWhichACopyOverTheViewersPictureLimitsFitsWhenTheSessionsAudioLeavesItOverTheMaximum(
          StepBesideCopyOverTheLimits expected) {
    var session = createCopyOverThePictureLimitsWithAac51(expected.maxBitrate());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("aac", expected.channels(), expected.bitrate());
    assertDeliversTheSessionsAudioWithinTheMaximumBitrate(session, expected.maxBitrate());
  }

  private static Stream<StepBesideCopyOverTheLimits>
      maximumsAndTheFirstAudioStepBesideACopyOverThePictureLimits() {
    var aac51 = StepBesideCopyOverTheLimits.builder().channels(6).bitrate(320_000L);
    var aacStereo = StepBesideCopyOverTheLimits.builder().channels(2).bitrate(128_000L);
    return Stream.of(
        aac51.maxBitrate(4_883_999).build(),
        aac51.maxBitrate(4_820_000).build(),
        aacStereo.maxBitrate(4_819_999).build());
  }

  @Builder
  private record StepBesideCopyOverTheLimits(int maxBitrate, int channels, long bitrate) {}

  // At 1 Mb/s even the lowest audio step leaves the 4.5 Mb/s copy over the maximum. A lower step
  // would not bring it within the maximum, so the copied track stays (ADR 0050).
  @Test
  @DisplayName(
      "Should keep the session's audio beside a copy over the viewer's picture limits when no audio"
          + " step fits the maximum bitrate")
  void shouldKeepTheSessionsAudioBesideACopyOverTheViewersPictureLimitsWhenNoAudioStepFits() {
    var session = createCopyOverThePictureLimitsWithAac51(1_000_000);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, 6, 384_000L);
  }

  // A 3840x1920 HEVC source with 4.5 Mb/s of video beside a 384 kb/s AAC 5.1 track, for a client
  // that accepts the HEVC copy and AAC up to 5.1 but no encode of the video, because it lists only
  // HEVC Main 10, under Auto's 1080-line maximum and the given maximum bitrate.
  private StreamSession createCopyOverThePictureLimitsWithAac51(int maxBitrate) {
    var probe = wideUhdHevcProbe().bitrate(5_000_000L);
    var streams =
        List.of(
            ProbeFixture.videoStreamBuilder(probe.build())
                .bitrate(OptionalLong.of(4_500_000L))
                .build(),
            ProbeFixture.audioStreamBuilder("aac")
                .index(1)
                .channels(OptionalInt.of(6))
                .bitrate(OptionalLong.of(384_000L))
                .build());
    probeResults.setDefaultOutcome(ProbeFixture.completeProbe(probe.streams(streams).build()));
    var declaration =
        hevcMain10OnlyDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().maxChannels(6).build()))
            .build();
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxHeight(1080)
            .maxBitrate(maxBitrate)
            .build();

    return accepted(createSessionDeclaring(declaration, options));
  }

  // The 2.95 Mb/s copy fits a maximum of 3.72 Mb/s beside its 768 kb/s E-AC-3. The variants share
  // that audio (ADR 0043), so 3 Mb/s 720p costs too much. It would fit beside the 640 kb/s step.
  @Test
  @DisplayName(
      "Should leave out a lower variant when it fits the maximum bitrate only beside a lower audio"
          + " step than the copy's")
  void shouldLeaveOutALowerVariantWhenItFitsTheMaximumBitrateOnlyBesideALowerAudioStep() {
    var session =
        createCopySessionWithSurroundOpus(
            surroundOpusSource()
                .options(autoOptions().maxBitrate(3_720_000).build())
                .videoBitrate(OptionalLong.of(2_950_000L))
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(768_000L);
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("480p", "360p");
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private Outcome<StreamSession, CreateStreamSessionRejection> createSessionDeclaring(
      ClientCapabilityDeclaration declaration, StreamingOptions options) {
    return rig.createSessionDeclaring(declaration, options);
  }

  private StreamSession createDtsSession(
      MediaProbe.MediaProbeBuilder probe, int sourceChannels, StreamingOptions options) {
    return rig.createDtsSession(probe, sourceChannels, options);
  }
}
