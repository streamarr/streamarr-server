package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.h264Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SEVEN_ONE;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SURROUND;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.upTo;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static com.streamarr.server.support.SessionAudioDeliveryTestSupport.renditionsOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackDecision;
import com.streamarr.server.services.streaming.PlaybackDelivery;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig.TrackLayout;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Audio Rendition Decision Tests")
class AudioRenditionDecisionTest {

  private static final ExecutionTargetId NVENC_WORKER = new ExecutionTargetId("nvenc-worker");
  private static final ExecutionTargetId RENDITIONS_WORKER =
      new ExecutionTargetId("renditions-worker");
  private static final TrackLayout MONO = new TrackLayout("mono", 1);
  private static final TrackLayout FOUR_POINT_ZERO = new TrackLayout("4.0", 4);
  private static final TrackLayout QUAD = new TrackLayout("quad", 4);
  private static final TrackLayout FOUR_POINT_ONE = new TrackLayout("4.1", 5);
  private static final TrackLayout SEVEN_POINT_ZERO = new TrackLayout("7.0", 7);
  private static final Duration MEDIA_END = Duration.ofSeconds(7_200);
  private static final Duration A_SEGMENT_BEFORE_THE_END = Duration.ofSeconds(7_194);
  // On 6 s segments, media that ends here has a last segment of 3 s, which starts at 7,194 s.
  private static final Duration END_OF_A_SHORT_LAST_SEGMENT = Duration.ofSeconds(7_197);
  // Keyframes this far apart open a copied video's segments at 0, 6.5, 13, 19.5 and 26 s.
  private static final Duration KEYFRAMES_APART = Duration.ofMillis(6_500);
  private static final Duration FRENCH_END = Duration.ofSeconds(23);

  private final AudioSessionRig rig = new AudioSessionRig();
  private final HlsPlaylistService playlists =
      new HlsPlaylistService(
          StreamingProperties.builder()
              .targetSegmentDuration(AudioSessionRig.SEGMENT_DURATION)
              .sessionTimeout(Duration.ofSeconds(60))
              .build(),
          UploadBudgetFixture.OFF);

  @BeforeEach
  void setUp() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
  }

  @Test
  @DisplayName(
      "Should plan a copied rendition for each audio language when a worker delivers audio"
          + " renditions")
  void shouldPlanACopiedRenditionForEachAudioLanguageWhenAWorkerDeliversAudioRenditions() {
    var session =
        rig.createSession(
            sessionWith(english("aac", STEREO).isDefault(true), track("fre", "aac", STEREO))
                .declaration(declaring()));

    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(1)
                .renditions(List.of(Delivered.copied(1, "aac", 2), Delivered.copied(2, "aac", 2)))
                .build());
  }

  @Test
  @DisplayName(
      "Should multiplex the default track's audio when no worker delivers audio renditions")
  void shouldMultiplexTheDefaultTracksAudioWhenNoWorkerDeliversAudioRenditions() {
    rig.transcodeExecutor().setDeliversAudioRenditions(false);

    var session =
        rig.createSession(
            sessionWith(english("aac", STEREO).isDefault(true), track("fre", "aac", STEREO))
                .declaration(declaring()));

    assertThat(session.getTranscodeDecision().audioDelivery())
        .isInstanceOf(SessionAudioDelivery.Multiplexed.class);
  }

  // A worker that lists no audio renditions refuses the session's jobs, so every variant runs the
  // encoder of a worker that delivers them (#1211).
  @Test
  @DisplayName(
      "Should choose the encoder of a worker that delivers audio renditions for every variant when a"
          + " hardware worker that delivers none is free first")
  void
      shouldChooseTheEncoderOfAWorkerThatDeliversAudioRenditionsWhenAHardwareWorkerThatDeliversNoneIsFreeFirst() {
    useAHardwareWorkerWithoutAudioRenditionsBeforeALibx264WorkerWithThem();

    var session = rig.createSession(encodedRenditionsSession());

    assertThat(session.getTranscodeDecision().audioRenditionStreamIndexes()).containsExactly(1, 2);
    assertThat(session.getVariantEncoders().values())
        .isNotEmpty()
        .extracting(VariantEncoder::encoder)
        .containsOnly(libx264());
    assertThat(
            rig.transcodeExecutor()
                .runningExecutionTarget(
                    session.getRegistration(), session.getVariants().getFirst().label()))
        .contains(RENDITIONS_WORKER);
  }

  // A start whose free eligible worker left runs no job on an encoder that eligibility excluded.
  @Test
  @DisplayName(
      "Should refuse the stream session for lack of capacity when the only worker that delivers its"
          + " audio renditions leaves before the encoder choice")
  void
      shouldRefuseTheStreamSessionForLackOfCapacityWhenTheOnlyWorkerThatDeliversItsAudioRenditionsLeaves() {
    useAHardwareWorkerWithoutAudioRenditionsBeforeALibx264WorkerWithThem();
    var executor = rig.transcodeExecutor();
    executor.runBeforeNextDecisionEncoderRead(
        () -> executor.setExecutionTargets(List.of(NVENC_WORKER)));

    var outcome = rig.requestSession(encodedRenditionsSession());

    assertThat(rejectionOf(outcome))
        .isInstanceOf(CreateStreamSessionRejection.TranscodeCapacityUnavailable.class);
    assertThat(executor.getStartedRequests()).isEmpty();
    assertThat(rig.runtimeRegistry().findAll()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should choose the encoder of a busy worker that delivers audio renditions when a resume"
          + " past the media end starts no job and only a hardware worker that delivers none is"
          + " free")
  void
      shouldChooseTheEncoderOfABusyWorkerThatDeliversAudioRenditionsWhenAResumePastTheEndStartsNoJob() {
    useAHardwareWorkerWithoutAudioRenditionsBeforeALibx264WorkerWithThem();
    rig.transcodeExecutor().limitJobSlots(RENDITIONS_WORKER, 0);

    var session =
        rig.createSession(
            encodedRenditionsSession().startPosition(Optional.of(Duration.ofDays(1))));

    assertThat(session.getVariantEncoders().values())
        .isNotEmpty()
        .extracting(VariantEncoder::encoder)
        .containsOnly(libx264());
    assertThat(rig.transcodeExecutor().getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName("Should multiplex the video alone when the file has no audio track")
  void shouldMultiplexTheVideoAloneWhenTheFileHasNoAudioTrack() {
    var session = rig.createSession(sessionWith().declaration(declaring()));

    assertThat(session.getTranscodeDecision().audioDelivery())
        .isInstanceOf(SessionAudioDelivery.Multiplexed.class);
  }

  @Test
  @DisplayName(
      "Should multiplex the video alone when the probe names no codec for the file's only audio"
          + " track")
  void shouldMultiplexTheVideoAloneWhenTheProbeNamesNoCodecForTheFilesOnlyAudioTrack() {
    var session =
        rig.createSession(
            sessionWith(english("ac3", SURROUND).isDefault(true).codec(Optional.empty()))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(session.getTranscodeDecision().audioDecision().mode()).isEqualTo(AudioMode.NONE);
    assertThat(session.getTranscodeDecision().audioDelivery())
        .isInstanceOf(SessionAudioDelivery.Multiplexed.class);
  }

  @Test
  @DisplayName(
      "Should copy each track in the copied default track's codec and encode every other track to"
          + " it when the declaration covers the other codecs too")
  void
      shouldCopyEachTrackInTheDefaultTracksCodecAndEncodeEveryOtherTrackToItWhenTheDeclarationCoversTheOtherCodecsToo() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true),
                    track("fre", "eac3", SURROUND),
                    track("spa", "ac3", STEREO),
                    track("ger", "aac", STEREO))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.EAC3, 6))));

    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(1)
                .renditions(
                    List.of(
                        Delivered.copied(1, "ac3", 6),
                        Delivered.encoded(2, "ac3", 6),
                        Delivered.copied(3, "ac3", 2),
                        Delivered.encoded(4, "ac3", 2)))
                .build());
  }

  @Test
  @DisplayName(
      "Should encode a track in the session's codec when its entry accepts fewer channels than the"
          + " track holds")
  void shouldEncodeATrackInTheSessionsCodecWhenItsEntryAcceptsFewerChannelsThanTheTrackHolds() {
    var session =
        rig.createSession(
            sessionWith(english("aac", STEREO).isDefault(true), track("fre", "aac", SURROUND))
                .declaration(declaring()));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "aac", 2), Delivered.encoded(2, "aac", 2));
  }

  @Test
  @DisplayName(
      "Should encode a track in the session's codec when the declaration does not cover its codec"
          + " string")
  void shouldEncodeATrackInTheSessionsCodecWhenTheDeclarationDoesNotCoverItsCodecString() {
    var session =
        rig.createSession(
            sessionWith(
                    english("aac", STEREO).isDefault(true),
                    track("fre", "aac", STEREO).codecString(Optional.of("mp4a.40.1")))
                .declaration(declaring()));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "aac", 2), Delivered.encoded(2, "aac", 2));
  }

  @Test
  @DisplayName(
      "Should copy the FLAC default track and encode the AAC track to FLAC at 16 bits when the"
          + " client declares FLAC")
  void shouldCopyTheFlacDefaultTrackAndEncodeTheAacTrackToFlacAt16BitsWhenTheClientDeclaresFlac() {
    var session =
        rig.createSession(
            sessionWith(english("flac", SURROUND).isDefault(true), track("fre", "aac", STEREO))
                .declaration(declaring(upTo(AudioCodec.FLAC, 6))));

    var planned = renditionsOf(session);
    assertThat(delivered(planned))
        .containsExactly(Delivered.copied(1, "flac", 6), Delivered.encoded(2, "flac", 2));
    assertThat(writtenBitDepths(planned)).isEqualTo(Map.of(2, 16));
  }

  @Test
  @DisplayName(
      "Should encode the DTS core default track and the AAC track to FLAC at 16 bits when a FLAC"
          + " entry accepts 6 channels")
  void
      shouldEncodeTheDtsCoreDefaultTrackAndTheAacTrackToFlacAt16BitsWhenAFlacEntryAccepts6Channels() {
    var session =
        rig.createSession(
            sessionWith(dtsCore().isDefault(true), track("fre", "aac", STEREO))
                .declaration(declaring(upTo(AudioCodec.FLAC, 6))));

    var planned = renditionsOf(session);
    assertThat(delivered(planned))
        .containsExactly(Delivered.encoded(1, "flac", 6), Delivered.encoded(2, "flac", 2));
    assertThat(writtenBitDepths(planned)).isEqualTo(Map.of(1, 16, 2, 16));
  }

  // With framing, FLAC adds 962,646 b/s on average and 2,378,462 b/s at the peak of 121 frames.
  @Test
  @DisplayName(
      "Should keep 24 bits when the default track is 24-bit WavPack and the client declares FLAC")
  void shouldKeep24BitsWhenTheDefaultTrackIs24BitWavPackAndTheClientDeclaresFlac() {
    var session =
        rig.createSession(
            sessionWith(wavPack("s32p").bitDepth(OptionalInt.of(24)).isDefault(true))
                .videoBitrate(OptionalLong.of(5_000_000))
                .declaration(declaring(upTo(AudioCodec.FLAC, 2))));

    var planned = renditionsOf(session);
    assertThat(delivered(planned)).containsExactly(Delivered.encoded(1, "flac", 2));
    assertThat(playlists.generateMultivariantPlaylist(session, "t"))
        .contains("BANDWIDTH=8378462,AVERAGE-BANDWIDTH=5962646,");
    assertThat(planned.defaultTrackDecision().bitrate()).isEqualTo(960_000L);
    assertThat(writtenBitDepths(planned)).isEqualTo(Map.of(1, 24));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = AudioCodec.class,
      names = {"FLAC", "ALAC"})
  @DisplayName(
      "Should choose the written depth of each WavPack track when the session encodes it to FLAC or ALAC")
  void shouldChooseTheWrittenDepthOfEachWavPackTrackWhenTheSessionEncodesItToFlacOrAlac(
      AudioCodec codec) {
    var session =
        rig.createSession(
            sessionWith(
                    english(codec.probedName(), STEREO).isDefault(true),
                    wavPack("s16p").bitDepth(OptionalInt.of(16)),
                    wavPack("s32p").bitDepth(OptionalInt.of(24)),
                    wavPack("s32p").bitDepth(OptionalInt.of(32)),
                    wavPack("fltp").bitDepth(OptionalInt.of(32)),
                    wavPack("s16p").bitDepth(OptionalInt.empty()),
                    track("spa", "aac", STEREO),
                    track("ger", "dts", STEREO)
                        .audioProfile(Optional.of("DTS"))
                        .bitDepth(OptionalInt.of(24)))
                .declaration(declaring(upTo(codec, 2))));

    var planned = renditionsOf(session);
    assertThat(planned.renditions())
        .extracting(rendition -> rendition.decision().codec())
        .containsOnly(codec.probedName());
    assertThat(writtenBitDepths(planned))
        .isEqualTo(Map.of(2, 16, 3, 24, 4, 24, 5, 24, 6, 24, 7, 16, 8, 16));
  }

  @Test
  @DisplayName(
      "Should encode the DTS core default track and the AAC track to E-AC-3 when the client"
          + " declares E-AC-3 and no FLAC")
  void shouldEncodeTheDtsCoreDefaultTrackAndTheAacTrackToEac3WhenTheClientDeclaresEac3AndNoFlac() {
    var session =
        rig.createSession(
            sessionWith(dtsCore().isDefault(true), track("fre", "aac", STEREO))
                .declaration(declaring(upTo(AudioCodec.EAC3, 6))));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.encoded(1, "eac3", 6), Delivered.encoded(2, "eac3", 2));
  }

  // ADR 0043: the server never encodes TrueHD or DTS, so in a TrueHD or DTS session only a covered
  // copy in that codec gets a rendition, even beside a track that the declaration covers.
  @Test
  @DisplayName(
      "Should copy the TrueHD default track and list the AC-3 track as a replacement audio track"
          + " when the client declares TrueHD")
  void
      shouldCopyTheTrueHdDefaultTrackAndListTheAc3TrackAsAReplacementAudioTrackWhenTheClientDeclaresTrueHd() {
    var session =
        rig.createSession(
            sessionWith(trueHd(SEVEN_ONE).isDefault(true), english("ac3", SURROUND))
                .declaration(
                    declaring(
                        upTo(AudioCodec.TRUEHD, 8),
                        upTo(AudioCodec.AC3, 6),
                        upTo(AudioCodec.FLAC, 8))));

    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(1)
                .renditions(List.of(Delivered.copied(1, "truehd", 8)))
                .replacementAudioTracks(List.of(2))
                .build());
  }

  @Test
  @DisplayName(
      "Should copy the DTS core default track and list the AAC track as a replacement audio track"
          + " when the client declares DTS")
  void
      shouldCopyTheDtsCoreDefaultTrackAndListTheAacTrackAsAReplacementAudioTrackWhenTheClientDeclaresDts() {
    var session =
        rig.createSession(
            sessionWith(dtsCore().isDefault(true), track("fre", "aac", STEREO))
                .declaration(declaring(upTo(AudioCodec.DTS, 6))));

    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(1)
                .renditions(List.of(Delivered.copied(1, "dts", 6)))
                .replacementAudioTracks(List.of(2))
                .build());
  }

  @Test
  @DisplayName(
      "Should copy each TrueHD track that the TrueHD entry accepts and list a TrueHD track over its"
          + " maximum as a replacement audio track")
  void
      shouldCopyEachTrueHdTrackThatTheTrueHdEntryAcceptsAndListATrueHdTrackOverItsMaximumAsAReplacementAudioTrack() {
    var session =
        rig.createSession(
            sessionWith(
                    trueHd(SURROUND).isDefault(true),
                    trueHd(SURROUND).language(Optional.of("fre")),
                    trueHd(SEVEN_ONE).language(Optional.of("ger")))
                .declaration(declaring(upTo(AudioCodec.TRUEHD, 6), upTo(AudioCodec.FLAC, 8))));

    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(1)
                .renditions(
                    List.of(Delivered.copied(1, "truehd", 6), Delivered.copied(2, "truehd", 6)))
                .replacementAudioTracks(List.of(3))
                .build());
  }

  // A copy cannot carry the silence after an early end.
  @Test
  @DisplayName(
      "Should list a DTS track as a replacement audio track when it ends a segment or more before"
          + " the media end of a DTS session")
  void
      shouldListADtsTrackAsAReplacementAudioTrackWhenItEndsASegmentOrMoreBeforeTheMediaEndOfADtsSession() {
    var session =
        rig.createSession(
            sessionWith(
                    dtsCore().isDefault(true).endTime(Optional.of(MEDIA_END)),
                    dtsCore()
                        .language(Optional.of("fre"))
                        .endTime(Optional.of(Duration.ofSeconds(3_600))))
                .videoEnd(Optional.of(MEDIA_END))
                .declaration(declaring(upTo(AudioCodec.DTS, 6))));

    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(1)
                .renditions(List.of(Delivered.copied(1, "dts", 6)))
                .replacementAudioTracks(List.of(2))
                .build());
  }

  @Test
  @DisplayName(
      "Should multiplex the TrueHD copy when the TrueHD default track ends a segment or more before"
          + " the media end")
  void shouldMultiplexTheTrueHdCopyWhenTheTrueHdDefaultTrackEndsASegmentOrMoreBeforeTheMediaEnd() {
    var session =
        rig.createSession(
            sessionWith(
                    trueHd(SURROUND)
                        .isDefault(true)
                        .endTime(Optional.of(Duration.ofSeconds(3_600))),
                    trueHd(SURROUND).language(Optional.of("fre")).endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(MEDIA_END))
                .declaration(declaring(upTo(AudioCodec.TRUEHD, 6))));

    var decision = session.getTranscodeDecision();
    assertThat(decision.audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::codec)
        .containsExactly(AudioMode.COPY, "truehd");
    assertThat(decision.audioDelivery()).isInstanceOf(SessionAudioDelivery.Multiplexed.class);
  }

  @Test
  @DisplayName(
      "Should encode a 4.0 track as AAC 4.0 and a quad track as AAC stereo when the session's codec"
          + " is AAC")
  void shouldEncodeA40TrackAsAac40AndAQuadTrackAsAacStereoWhenTheSessionsCodecIsAac() {
    var session =
        rig.createSession(
            sessionWith(
                    english("aac", STEREO).isDefault(true),
                    track("fre", "ac3", FOUR_POINT_ZERO),
                    track("spa", "ac3", QUAD))
                .declaration(declaring(upTo(AudioCodec.AAC, 6))));

    assertThat(encodedLayouts(renditionsOf(session))).isEqualTo(Map.of(2, "4.0", 3, "stereo"));
  }

  @Test
  @DisplayName(
      "Should encode a 5.1 track to FLAC stereo when the FLAC entry of a FLAC session accepts two"
          + " channels")
  void shouldEncodeA51TrackToFlacStereoWhenTheFlacEntryOfAFlacSessionAcceptsTwoChannels() {
    var session =
        rig.createSession(
            sessionWith(english("flac", STEREO).isDefault(true), track("fre", "ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.FLAC, 2))));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "flac", 2), Delivered.encoded(2, "flac", 2));
  }

  @Test
  @DisplayName(
      "Should encode a TrueHD 7.1 track to FLAC 5.1 at 24 bits when the FLAC entry of a FLAC"
          + " session accepts 6 channels")
  void shouldEncodeATrueHd71TrackToFlac51At24BitsWhenTheFlacEntryOfAFlacSessionAccepts6Channels() {
    var session =
        rig.createSession(
            sessionWith(
                    english("flac", SURROUND).isDefault(true),
                    track("fre", "truehd", SEVEN_ONE).bitDepth(OptionalInt.of(24)))
                .declaration(declaring(upTo(AudioCodec.FLAC, 6))));

    var planned = renditionsOf(session);
    assertThat(delivered(planned))
        .containsExactly(Delivered.copied(1, "flac", 6), Delivered.encoded(2, "flac", 6));
    assertThat(writtenBitDepths(planned)).isEqualTo(Map.of(2, 24));
  }

  @Test
  @DisplayName(
      "Should encode a FLAC track to FLAC when the FLAC entry refuses its minimum block size")
  void shouldEncodeAFlacTrackToFlacWhenTheFlacEntryRefusesItsMinimumBlockSize() {
    var flacEntry =
        audioEntryBuilder(AudioCodec.FLAC).maxChannels(8).minBlockSize(OptionalInt.of(192)).build();

    var session =
        rig.createSession(
            sessionWith(
                    flacWithBlocksOf(4_096, SURROUND).isDefault(true),
                    flacWithBlocksOf(144, STEREO).language(Optional.of("fre")))
                .declaration(declaring(flacEntry)));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "flac", 6), Delivered.encoded(2, "flac", 2));
  }

  @Test
  @DisplayName(
      "Should list a track without a sample rate as a replacement audio track when the session's"
          + " codec is FLAC")
  void shouldListATrackWithoutASampleRateAsAReplacementAudioTrackWhenTheSessionsCodecIsFlac() {
    var session =
        rig.createSession(
            sessionWith(
                    english("flac", SURROUND).isDefault(true),
                    track("fre", "ac3", SURROUND).sampleRate(OptionalInt.empty()))
                .declaration(declaring(upTo(AudioCodec.FLAC, 6))));

    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(1)
                .renditions(List.of(Delivered.copied(1, "flac", 6)))
                .replacementAudioTracks(List.of(2))
                .build());
  }

  @Test
  @DisplayName(
      "Should copy the Opus default track and encode the AC-3 track to Opus 5.1 when the Opus entry"
          + " accepts 6 channels")
  void shouldCopyTheOpusDefaultTrackAndEncodeTheAc3TrackToOpus51WhenTheOpusEntryAccepts6Channels() {
    var session =
        rig.createSession(
            sessionWith(english("opus", STEREO).isDefault(true), track("fre", "ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.OPUS, 6))));

    var planned = renditionsOf(session);
    assertThat(delivered(planned))
        .containsExactly(Delivered.copied(1, "opus", 2), Delivered.encoded(2, "opus", 6));
    assertThat(encodedLayouts(planned)).isEqualTo(Map.of(2, "5.1"));
  }

  @Test
  @DisplayName(
      "Should encode the quad track to Opus mono when the Opus entry of an Opus session accepts 1"
          + " channel")
  void shouldEncodeTheQuadTrackToOpusMonoWhenTheOpusEntryOfAnOpusSessionAccepts1Channel() {
    var session =
        rig.createSession(
            sessionWith(english("opus", MONO).isDefault(true), track("fre", "ac3", QUAD))
                .declaration(declaring(upTo(AudioCodec.OPUS, 1))));

    var planned = renditionsOf(session);
    assertThat(delivered(planned))
        .containsExactly(Delivered.copied(1, "opus", 1), Delivered.encoded(2, "opus", 1));
    assertThat(encodedLayouts(planned)).isEqualTo(Map.of(2, "mono"));
  }

  @ParameterizedTest(name = "Opus entry of {0} channels: {1}")
  @CsvSource({"8, 7.1, 8", "6, 5.0, 5"})
  @DisplayName(
      "Should encode a 7.0 track to Opus 7.1 or 5.0 when the Opus entry of an Opus session accepts"
          + " 8 or 6 channels")
  void shouldEncodeA70TrackToOpus71Or50WhenTheOpusEntryOfAnOpusSessionAccepts8Or6Channels(
      int maxChannels, String layout, int channels) {
    var session =
        rig.createSession(
            sessionWith(
                    english("opus", STEREO).isDefault(true),
                    track("fre", "truehd", SEVEN_POINT_ZERO))
                .declaration(declaring(upTo(AudioCodec.OPUS, maxChannels))));

    var planned = renditionsOf(session);
    assertThat(delivered(planned))
        .containsExactly(Delivered.copied(1, "opus", 2), Delivered.encoded(2, "opus", channels));
    assertThat(encodedLayouts(planned)).isEqualTo(Map.of(2, layout));
  }

  @Test
  @DisplayName(
      "Should encode each track in the smallest ALAC layout that keeps its speakers, or a downmix,"
          + " when the client declares ALAC")
  void
      shouldEncodeEachTrackInTheSmallestAlacLayoutThatKeepsItsSpeakersOrADownmixWhenTheClientDeclaresAlac() {
    var session =
        rig.createSession(
            sessionWith(
                    english("alac", STEREO).isDefault(true),
                    track("fre", "ac3", QUAD),
                    track("spa", "pcm_s24le", FOUR_POINT_ONE),
                    track("ger", "truehd", SEVEN_ONE).bitDepth(OptionalInt.of(24)))
                .declaration(declaring(upTo(AudioCodec.ALAC, 8))));

    var planned = renditionsOf(session);
    assertThat(delivered(planned))
        .containsExactly(
            Delivered.copied(1, "alac", 2),
            Delivered.encoded(2, "alac", 5),
            Delivered.encoded(3, "alac", 7),
            Delivered.encoded(4, "alac", 6));
    assertThat(encodedLayouts(planned)).isEqualTo(Map.of(2, "5.0", 3, "6.1(back)", 4, "5.1"));
    assertThat(writtenBitDepths(planned)).isEqualTo(Map.of(2, 16, 3, 24, 4, 24));
  }

  @Test
  @DisplayName(
      "Should encode a quad track to ALAC stereo when the ALAC entry accepts fewer channels than"
          + " its padded layout")
  void shouldEncodeAQuadTrackToAlacStereoWhenTheAlacEntryAcceptsFewerChannelsThanItsPaddedLayout() {
    var session =
        rig.createSession(
            sessionWith(english("alac", STEREO).isDefault(true), track("fre", "ac3", QUAD))
                .declaration(declaring(upTo(AudioCodec.ALAC, 4))));

    var planned = renditionsOf(session);
    assertThat(delivered(planned))
        .containsExactly(Delivered.copied(1, "alac", 2), Delivered.encoded(2, "alac", 2));
    assertThat(encodedLayouts(planned)).isEqualTo(Map.of(2, "stereo"));
  }

  @Test
  @DisplayName(
      "Should list a track without a sample rate as a replacement audio track when the session's"
          + " codec is ALAC")
  void shouldListATrackWithoutASampleRateAsAReplacementAudioTrackWhenTheSessionsCodecIsAlac() {
    var session =
        rig.createSession(
            sessionWith(
                    english("alac", STEREO).isDefault(true),
                    track("fre", "ac3", SURROUND).sampleRate(OptionalInt.empty()))
                .declaration(declaring(upTo(AudioCodec.ALAC, 8))));

    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(1)
                .renditions(List.of(Delivered.copied(1, "alac", 2)))
                .replacementAudioTracks(List.of(2))
                .build());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = AudioCodec.class,
      names = {"OPUS", "ALAC"})
  @DisplayName(
      "Should encode the copied default track's rendition in its codec when the track is Opus or"
          + " ALAC and ends a segment or more before the media end")
  void
      shouldEncodeTheCopiedDefaultTracksRenditionInItsCodecWhenTheTrackIsOpusOrAlacAndEndsASegmentOrMoreBeforeTheMediaEnd(
          AudioCodec codec) {
    var session =
        rig.createSession(
            sessionWith(
                    english(codec.probedName(), STEREO)
                        .isDefault(true)
                        .endTime(Optional.of(Duration.ofSeconds(3_600))),
                    track("fre", codec.probedName(), STEREO).endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(MEDIA_END))
                .declaration(declaring(upTo(codec, 2))));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(
            Delivered.encoded(1, codec.probedName(), 2),
            Delivered.copied(2, codec.probedName(), 2));
  }

  // The worker writes no audio rendition segment for an interval without samples, so a stream
  // session that advertised the segment from 7,200 s would answer it as passed over with 404.
  @Test
  @DisplayName(
      "Should end a stream session at its copied default track's last media segment when the track"
          + " ends less than a segment before the media end and plays in a copied rendition")
  void
      shouldEndAStreamSessionAtItsCopiedDefaultTracksLastMediaSegmentWhenTheTrackEndsLessThanASegmentBeforeTheMediaEndAndPlaysInACopiedRendition() {
    var mediaEnd = MEDIA_END.plusSeconds(4);
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND)
                        .isDefault(true)
                        .endTime(Optional.of(MEDIA_END.minusSeconds(1))),
                    track("fre", "ac3", SURROUND).endTime(Optional.of(mediaEnd)))
                .videoEnd(Optional.of(mediaEnd))
                .probe(endingAt(mediaEnd))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    var rendition = playlists.generateAudioRenditionPlaylist(session, "t");

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.copied(2, "ac3", 6));
    assertThat(session.getMediaEnd()).isEqualTo(MEDIA_END);
    assertThat(rendition.lines().filter(line -> line.startsWith("segment")).count())
        .isEqualTo(MEDIA_END.dividedBy(AudioSessionRig.SEGMENT_DURATION));
  }

  // The worker frames FLAC in a twentieth of a second, 2,400 samples at 48 kHz.
  @Test
  @DisplayName(
      "Should multiplex the session's audio when the copied FLAC default track ends early and the"
          + " FLAC entry refuses the server's FLAC frames")
  void
      shouldMultiplexTheSessionsAudioWhenTheCopiedFlacDefaultTrackEndsEarlyAndTheFlacEntryRefusesTheServersFlacFrames() {
    var flacEntry =
        audioEntryBuilder(AudioCodec.FLAC)
            .maxChannels(8)
            .minBlockSize(OptionalInt.of(4_096))
            .build();

    var session =
        rig.createSession(
            sessionWith(
                    flacWithBlocksOf(4_096, SURROUND)
                        .isDefault(true)
                        .endTime(Optional.of(Duration.ofSeconds(3_600))),
                    flacWithBlocksOf(4_096, SURROUND)
                        .language(Optional.of("fre"))
                        .endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(MEDIA_END))
                .declaration(declaring(flacEntry)));

    assertThat(session.getTranscodeDecision().audioDecision().mode()).isEqualTo(AudioMode.COPY);
    assertThat(session.getTranscodeDecision().audioDelivery())
        .isInstanceOf(SessionAudioDelivery.Multiplexed.class);
  }

  @Test
  @DisplayName(
      "Should list a track as a replacement audio track when the probe names no codec for it")
  void shouldListATrackAsAReplacementAudioTrackWhenTheProbeNamesNoCodecForIt() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true),
                    track("fre", "ac3", SURROUND).codec(Optional.empty()))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(plannedAudio(session).replacementAudioTracks()).containsExactly(2);
  }

  @Test
  @DisplayName(
      "Should mark the ranked track as the default rendition and keep the flagged track as a"
          + " rendition when another track of its language delivers better")
  void
      shouldMarkTheRankedTrackAsTheDefaultRenditionAndKeepTheFlaggedTrackAsARenditionWhenAnotherTrackOfItsLanguageDeliversBetter() {
    var session =
        rig.createSession(
            sessionWith(english("aac", STEREO).isDefault(true), english("flac", SURROUND))
                .declaration(declaring(upTo(AudioCodec.FLAC, 8))));

    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(2)
                .renditions(
                    List.of(Delivered.encoded(1, "flac", 2), Delivered.copied(2, "flac", 6)))
                .build());
  }

  @Test
  @DisplayName(
      "Should mark the chosen track as the default rendition and encode the flagged track to its"
          + " codec when the viewer chooses a track")
  void
      shouldMarkTheChosenTrackAsTheDefaultRenditionAndEncodeTheFlaggedTrackToItsCodecWhenTheViewerChoosesATrack() {
    var session =
        rig.createSession(
            sessionWith(english("ac3", SURROUND).isDefault(true), track("fre", "eac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.EAC3, 6)))
                .audioTrackPosition(OptionalInt.of(1)));

    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(2)
                .renditions(
                    List.of(Delivered.encoded(1, "eac3", 6), Delivered.copied(2, "eac3", 6)))
                .build());
  }

  // Beside the FLAC 7.1 encode's 3,840 kb/s, no encoded tier fits 3,000 kb/s; beside E-AC-3
  // 5.1, one does.
  @Test
  @DisplayName(
      "Should plan every rendition in the stepped codec when the maximum bitrate steps the default"
          + " track down beside an encoded video")
  void
      shouldPlanEveryRenditionInTheSteppedCodecWhenTheMaximumBitrateStepsTheDefaultTrackDownBesideAnEncodedVideo() {
    var session =
        rig.createSession(
            sessionWith(
                    english("truehd", SEVEN_ONE).isDefault(true).bitDepth(OptionalInt.of(24)),
                    track("fre", "aac", STEREO))
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .options(
                    StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(3_000_000))
                .declaration(declaring(upTo(AudioCodec.EAC3, 6), upTo(AudioCodec.FLAC, 8))));

    var planned = renditionsOf(session);
    assertThat(planned.renditions().getFirst().decision())
        .isEqualTo(session.getTranscodeDecision().audioDecision());
    assertThat(delivered(planned))
        .containsExactly(Delivered.encoded(1, "eac3", 6), Delivered.encoded(2, "eac3", 2));
  }

  @Test
  @DisplayName(
      "Should plan a rendition for each commentary, audio description and music-and-effects track"
          + " when the file holds a main track")
  void
      shouldPlanARenditionForEachCommentaryAudioDescriptionAndMusicAndEffectsTrackWhenTheFileHoldsAMainTrack() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true),
                    english("ac3", STEREO).comment(Optional.of(true)),
                    english("ac3", STEREO)
                        .audioProperties(Optional.of(marked(STEREO).visualImpaired(true).build())),
                    english("ac3", SURROUND)
                        .audioProperties(Optional.of(marked(SURROUND).cleanEffects(true).build())))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(
            Delivered.copied(1, "ac3", 6),
            Delivered.copied(2, "ac3", 2),
            Delivered.copied(3, "ac3", 2),
            Delivered.copied(4, "ac3", 6));
  }

  @Test
  @DisplayName(
      "Should leave a dependent track out of the renditions and the replacement audio tracks when"
          + " the file holds a main track")
  void
      shouldLeaveADependentTrackOutOfTheRenditionsAndTheReplacementAudioTracksWhenTheFileHoldsAMainTrack() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true),
                    english("ac3", STEREO)
                        .audioProperties(Optional.of(marked(STEREO).dependent(true).build())))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(1)
                .renditions(List.of(Delivered.copied(1, "ac3", 6)))
                .build());
  }

  @Test
  @DisplayName("Should multiplex the session's audio when the file's only audio track is dependent")
  void shouldMultiplexTheSessionsAudioWhenTheFilesOnlyAudioTrackIsDependent() {
    var session =
        rig.createSession(
            sessionWith(dependentEac3Stereo()).declaration(declaring(upTo(AudioCodec.EAC3, 6))));

    assertThat(session.getTranscodeDecision().audioDecision().mode()).isNotEqualTo(AudioMode.NONE);
    assertThat(session.getTranscodeDecision().audioDelivery())
        .isInstanceOf(SessionAudioDelivery.Multiplexed.class);
  }

  @Test
  @DisplayName("Should multiplex the session's audio when the viewer chooses a dependent track")
  void shouldMultiplexTheSessionsAudioWhenTheViewerChoosesADependentTrack() {
    var session =
        rig.createSession(
            sessionWith(english("eac3", SURROUND).isDefault(true), dependentEac3Stereo())
                .declaration(declaring(upTo(AudioCodec.EAC3, 6)))
                .audioTrackPosition(OptionalInt.of(1)));

    assertThat(session.getTranscodeDecision().audioDecision().mode()).isNotEqualTo(AudioMode.NONE);
    assertThat(session.getTranscodeDecision().audioDelivery())
        .isInstanceOf(SessionAudioDelivery.Multiplexed.class);
  }

  @Test
  @DisplayName(
      "Should encode a copyable track in the session's codec when it ends a segment or more before"
          + " the media end")
  void shouldEncodeACopyableTrackInTheSessionsCodecWhenItEndsASegmentOrMoreBeforeTheMediaEnd() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).endTime(Optional.of(MEDIA_END)),
                    track("fre", "ac3", SURROUND).endTime(Optional.of(Duration.ofSeconds(3_600))))
                .videoEnd(Optional.of(MEDIA_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.encoded(2, "ac3", 6));
  }

  @Test
  @DisplayName(
      "Should encode the copied default track's rendition in its codec when the track ends a"
          + " segment or more before the media end")
  void
      shouldEncodeTheCopiedDefaultTracksRenditionInItsCodecWhenTheTrackEndsASegmentOrMoreBeforeTheMediaEnd() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND)
                        .isDefault(true)
                        .endTime(Optional.of(Duration.ofSeconds(3_600))),
                    track("fre", "ac3", SURROUND).endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(MEDIA_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.encoded(1, "ac3", 6), Delivered.copied(2, "ac3", 6));
  }

  // The default track's rendition is encoded and padded (ADR 0037), so the copied track's early
  // end does not end the stream session.
  @Test
  @DisplayName(
      "Should end the session at the video's end when its copied default track ends a segment or"
          + " more before it")
  void shouldEndTheSessionAtTheVideosEndWhenItsCopiedDefaultTrackEndsASegmentOrMoreBeforeIt() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND)
                        .isDefault(true)
                        .endTime(Optional.of(Duration.ofSeconds(3_600))),
                    track("fre", "ac3", SURROUND).endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(MEDIA_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(session.getMediaEnd()).isEqualTo(MEDIA_END);
  }

  // Playback details show the default track's delivery before the player's first audio request.
  @Test
  @DisplayName(
      "Should report the default track's encode in the playback decision when its copied default"
          + " track ends a segment or more before the video")
  void shouldReportTheDefaultTracksEncodeInThePlaybackDecisionWhenItsCopiedDefaultTrackEndsEarly() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND)
                        .isDefault(true)
                        .endTime(Optional.of(Duration.ofSeconds(3_600))),
                    track("fre", "ac3", SURROUND).endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(MEDIA_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    var audio = PlaybackDecision.of(1, session.facts(), Optional.empty()).audio().orElseThrow();

    assertThat(audio.delivery()).isEqualTo(PlaybackDelivery.ENCODE);
    assertThat(audio.output().codec()).isEqualTo("ac3");
    assertThat(audio.output().channels()).hasValue(6);
  }

  // ADR 0094: a stream that the format attempt before delivered no sample of ends early.
  @Test
  @DisplayName(
      "Should encode a copyable track in the session's codec when an earlier format attempt's copy"
          + " of it delivered no sample")
  void
      shouldEncodeACopyableTrackInTheSessionsCodecWhenAnEarlierFormatAttemptsCopyOfItDeliveredNoSample() {
    var session =
        rig.createSession(
            sessionWith(english("ac3", SURROUND).isDefault(true), track("fre", "ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6)))
                .streamsEndingEarly(Set.of(2)));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.encoded(2, "ac3", 6));
    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
  }

  @Test
  @DisplayName(
      "Should encode the default track's rendition and copy the video to its end when an earlier"
          + " format attempt's copy of the default track delivered no sample")
  void
      shouldEncodeTheDefaultTracksRenditionAndCopyTheVideoToItsEndWhenAnEarlierFormatAttemptsCopyOfTheDefaultTrackDeliveredNoSample() {
    var session =
        rig.createSession(
            sessionWith(english("ac3", SURROUND).isDefault(true), track("fre", "ac3", SURROUND))
                .videoEnd(Optional.of(MEDIA_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6)))
                .streamsEndingEarly(Set.of(1)));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.encoded(1, "ac3", 6), Delivered.copied(2, "ac3", 6));
    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(session.getMediaEnd()).isEqualTo(MEDIA_END);
  }

  @Test
  @DisplayName(
      "Should encode the multiplexed audio when an earlier format attempt's copy of the default"
          + " track delivered no sample")
  void
      shouldEncodeTheMultiplexedAudioWhenAnEarlierFormatAttemptsCopyOfTheDefaultTrackDeliveredNoSample() {
    rig.transcodeExecutor().setDeliversAudioRenditions(false);

    var session =
        rig.createSession(
            sessionWith(english("ac3", SURROUND).isDefault(true))
                .declaration(declaring(upTo(AudioCodec.AC3, 6)))
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .streamsEndingEarly(Set.of(1)));

    assertThat(session.getTranscodeDecision().audioDelivery())
        .isInstanceOf(SessionAudioDelivery.Multiplexed.class);
    assertThat(session.getTranscodeDecision().audioDecision().mode())
        .isEqualTo(AudioMode.TRANSCODE);
  }

  @Test
  @DisplayName(
      "Should advertise the channels of the default track's encode when its copied AAC 7.1 default"
          + " track ends a segment or more before the video")
  void shouldAdvertiseTheChannelsOfTheDefaultTracksEncodeWhenItsCopiedAac71DefaultTrackEndsEarly() {
    var session =
        rig.createSession(
            sessionWith(
                    english("aac", SEVEN_ONE)
                        .isDefault(true)
                        .endTime(Optional.of(Duration.ofSeconds(3_600))),
                    track("fre", "aac", SEVEN_ONE).endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(MEDIA_END))
                .declaration(declaring(upTo(AudioCodec.AAC, 8))));

    var playlist = playlists.generateMultivariantPlaylist(session, "t");

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.encoded(1, "aac", 6), Delivered.copied(2, "aac", 8));
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-MEDIA:TYPE=AUDIO")))
        .satisfiesExactly(
            english -> assertThat(english).contains("DEFAULT=YES", "CHANNELS=\"6\"", "audio/1/"),
            french -> assertThat(french).contains("CHANNELS=\"8\"", "audio/2/"));
  }

  // An AAC encode is AAC-LC whatever the copied track's profile.
  @Test
  @DisplayName(
      "Should advertise the codec of the default track's encode when its copied HE-AAC default track"
          + " ends a segment or more before the video")
  void shouldAdvertiseTheCodecOfTheDefaultTracksEncodeWhenItsCopiedHeAacDefaultTrackEndsEarly() {
    var session =
        rig.createSession(
            sessionWith(
                    english("aac", STEREO)
                        .codecString(Optional.of("mp4a.40.5"))
                        .isDefault(true)
                        .endTime(Optional.of(Duration.ofSeconds(3_600))),
                    track("fre", "aac", STEREO).endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(MEDIA_END))
                .declaration(declaring()));

    var playlist = playlists.generateMultivariantPlaylist(session, "t");

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.encoded(1, "aac", 2), Delivered.copied(2, "aac", 2));
    assertThat(playlist).contains(",mp4a.40.2\"").doesNotContain("mp4a.40.5");
  }

  @Test
  @DisplayName(
      "Should list a track as a replacement audio track when it ends a segment or more after both"
          + " the video and the default track")
  void
      shouldListATrackAsAReplacementAudioTrackWhenItEndsASegmentOrMoreAfterBothTheVideoAndTheDefaultTrack() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND)
                        .isDefault(true)
                        .endTime(Optional.of(A_SEGMENT_BEFORE_THE_END)),
                    track("fre", "ac3", SURROUND).endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(A_SEGMENT_BEFORE_THE_END))
                .probe(endingAt(MEDIA_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(plannedAudio(session).replacementAudioTracks()).containsExactly(2);
  }

  @Test
  @DisplayName(
      "Should plan a rendition for a track whose end the probe states when it states no video end")
  void shouldPlanARenditionForATrackWhoseEndTheProbeStatesWhenItStatesNoVideoEnd() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true),
                    track("fre", "ac3", SURROUND).endTime(Optional.of(MEDIA_END)))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.copied(2, "ac3", 6));
  }

  @Test
  @DisplayName(
      "Should plan a rendition for a track that ends a segment after the video when the default"
          + " track ends with it")
  void shouldPlanARenditionForATrackThatEndsASegmentAfterTheVideoWhenTheDefaultTrackEndsWithIt() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).endTime(Optional.of(MEDIA_END)),
                    track("fre", "ac3", SURROUND).endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(A_SEGMENT_BEFORE_THE_END))
                .probe(endingAt(MEDIA_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(1)
                .renditions(List.of(Delivered.copied(1, "ac3", 6), Delivered.copied(2, "ac3", 6)))
                .build());
  }

  @Test
  @DisplayName(
      "Should plan a rendition for a track when it ends less than a segment after both the video"
          + " and the default track")
  void
      shouldPlanARenditionForATrackWhenItEndsLessThanASegmentAfterBothTheVideoAndTheDefaultTrack() {
    var justUnderASegmentBefore = A_SEGMENT_BEFORE_THE_END.plusMillis(1);

    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND)
                        .isDefault(true)
                        .endTime(Optional.of(justUnderASegmentBefore)),
                    track("fre", "ac3", SURROUND).endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(justUnderASegmentBefore))
                .probe(endingAt(MEDIA_END))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.copied(2, "ac3", 6));
  }

  // A track that a scan ends at or before the last segment's start ends less than a segment before
  // the media end here, so the rule of ADR 0094 for tracks that end early leaves it a copy.
  @ParameterizedTest(name = "{0}, track ending at {1} ms")
  @CsvSource({
    "COPY_OR_ENCODE, 7193000",
    "COPY_OR_ENCODE, 7194000",
    "ENCODE_ONLY, 7193000",
    "ENCODE_ONLY, 7194000"
  })
  @DisplayName(
      "Should encode a copyable track in the session's codec when a keyframe packet scan ends it at"
          + " or before the start of the last segment")
  void
      shouldEncodeACopyableTrackInTheSessionsCodecWhenAKeyframePacketScanEndsItAtOrBeforeTheStartOfTheLastSegment(
          VideoFormatConstraint constraint, long frenchEndMillis) {
    var session =
        rig.createSession(
            fileWhoseFrenchTrackEndsAt(Duration.ofMillis(frenchEndMillis))
                .scannedEnds(true)
                .videoFormatConstraint(constraint));

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo())
        .isEqualTo(constraint == VideoFormatConstraint.COPY_OR_ENCODE);
    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.encoded(2, "ac3", 6));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = VideoFormatConstraint.class,
      names = {"COPY_OR_ENCODE", "ENCODE_ONLY"})
  @DisplayName(
      "Should copy a track's rendition when a keyframe packet scan ends it after the start of the"
          + " last segment")
  void shouldCopyATracksRenditionWhenAKeyframePacketScanEndsItAfterTheStartOfTheLastSegment(
      VideoFormatConstraint constraint) {
    var session =
        rig.createSession(
            fileWhoseFrenchTrackEndsAt(Duration.ofMillis(7_194_001))
                .scannedEnds(true)
                .videoFormatConstraint(constraint));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.copied(2, "ac3", 6));
  }

  @Test
  @DisplayName(
      "Should copy a track's rendition when only its header ends it before the start of the last"
          + " segment")
  void shouldCopyATracksRenditionWhenOnlyItsHeaderEndsItBeforeTheStartOfTheLastSegment() {
    var session = rig.createSession(fileWhoseFrenchTrackEndsAt(Duration.ofSeconds(7_193)));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.copied(2, "ac3", 6));
  }

  // A keyframe less than 2 s before the media end opens no segment, so the last starts at 19.5 s.
  @Test
  @DisplayName(
      "Should copy a track's rendition when it ends after the keyframe that opens a copied video's"
          + " last segment")
  void shouldCopyATracksRenditionWhenItEndsAfterTheKeyframeThatOpensACopiedVideosLastSegment() {
    var session =
        rig.createSession(
            scannedFileEndingAt(Duration.ofSeconds(27)).keyframeInterval(KEYFRAMES_APART));

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.copied(2, "ac3", 6));
  }

  @Test
  @DisplayName(
      "Should encode a copyable track when it ends before the start of an encoded video's last"
          + " segment on the grid")
  void shouldEncodeACopyableTrackWhenItEndsBeforeTheStartOfAnEncodedVideosLastSegmentOnTheGrid() {
    var session =
        rig.createSession(
            scannedFileEndingAt(Duration.ofSeconds(27))
                .keyframeInterval(KEYFRAMES_APART)
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.encoded(2, "ac3", 6));
  }

  // The grid's final slot of 1 s merges into the segment that starts at 18 s.
  @Test
  @DisplayName(
      "Should copy a track's rendition when it ends in a last segment that merges the grid's final"
          + " slot")
  void shouldCopyATracksRenditionWhenItEndsInALastSegmentThatMergesTheGridsFinalSlot() {
    var session =
        rig.createSession(
            scannedFileEndingAt(Duration.ofSeconds(25))
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.copied(2, "ac3", 6));
  }

  // The copied default track ends the session with its segment at 24 s (ADR 0064), so the last
  // segment starts at 18 s, not at 24 s on the grid of the 29 s video.
  @Test
  @DisplayName(
      "Should copy every track's rendition when each ends inside the last segment of a session that"
          + " the copied default track ends")
  void
      shouldCopyEveryTracksRenditionWhenEachEndsInsideTheLastSegmentOfASessionThatTheCopiedDefaultTrackEnds() {
    var videoEnd = Duration.ofSeconds(29);
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND)
                        .isDefault(true)
                        .endTime(Optional.of(Duration.ofMillis(23_500))),
                    track("fre", "ac3", SURROUND).endTime(Optional.of(Duration.ofMillis(23_100))))
                .videoEnd(Optional.of(videoEnd))
                .probe(endingAt(videoEnd))
                .scannedEnds(true)
                .declaration(declaring(upTo(AudioCodec.AC3, 6)))
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY));

    assertThat(session.getMediaEnd()).isEqualTo(Duration.ofSeconds(24));
    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.copied(2, "ac3", 6));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = VideoFormatConstraint.class,
      names = {"COPY_OR_ENCODE", "ENCODE_ONLY"})
  @DisplayName(
      "Should encode a copyable track that ends before the last segment when the encoded default"
          + " track keeps the video's end")
  void
      shouldEncodeACopyableTrackThatEndsBeforeTheLastSegmentWhenTheEncodedDefaultTrackKeepsTheVideosEnd(
          VideoFormatConstraint constraint) {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND)
                        .isDefault(true)
                        .endTime(Optional.of(Duration.ofSeconds(3_600))),
                    track("fre", "ac3", SURROUND).endTime(Optional.of(Duration.ofSeconds(7_193))))
                .videoEnd(Optional.of(END_OF_A_SHORT_LAST_SEGMENT))
                .probe(endingAt(END_OF_A_SHORT_LAST_SEGMENT))
                .scannedEnds(true)
                .declaration(declaring(upTo(AudioCodec.AC3, 6)))
                .videoFormatConstraint(constraint));

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo())
        .isEqualTo(constraint == VideoFormatConstraint.COPY_OR_ENCODE);
    assertThat(session.getMediaEnd()).isEqualTo(END_OF_A_SHORT_LAST_SEGMENT);
    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.encoded(1, "ac3", 6), Delivered.encoded(2, "ac3", 6));
  }

  // A copy of the video fixed the media end at 26 s, and the encode that replaces it keeps that
  // end, whose last segment starts at 24 s: after the end of each track here.
  @Test
  @DisplayName(
      "Should encode each copyable track that ends before the last segment of a fixed media end"
          + " when a format is recovered")
  void
      shouldEncodeEachCopyableTrackThatEndsBeforeTheLastSegmentOfAFixedMediaEndWhenAFormatIsRecovered() {
    var fixedMediaEnd = Duration.ofSeconds(26);
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND)
                        .isDefault(true)
                        .endTime(Optional.of(Duration.ofMillis(20_100))),
                    track("fre", "ac3", SURROUND).endTime(Optional.of(FRENCH_END)))
                .videoEnd(Optional.of(fixedMediaEnd))
                .probe(endingAt(fixedMediaEnd))
                .scannedEnds(true)
                .declaration(declaring(upTo(AudioCodec.AC3, 6)))
                .fixedMediaEnd(Optional.of(fixedMediaEnd))
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY));

    assertThat(session.getMediaEnd()).isEqualTo(fixedMediaEnd);
    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.encoded(1, "ac3", 6), Delivered.encoded(2, "ac3", 6));
  }

  // A keyframe packet scan read the ends, so the French track's end does not make the video end
  // early, and the video is copied (ADR 0037).
  @Test
  @DisplayName(
      "Should list a track other than the default track as a replacement audio track when it ends"
          + " a segment or more after a copied video")
  void
      shouldListATrackOtherThanTheDefaultTrackAsAReplacementAudioTrackWhenItEndsASegmentOrMoreAfterACopiedVideo() {
    var session = rig.createSession(scannedFileWhoseFrenchTrackEndsASegmentAfterTheVideo());

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(plannedAudio(session))
        .isEqualTo(
            PlannedAudio.builder()
                .defaultTrack(1)
                .renditions(List.of(Delivered.copied(1, "ac3", 6)))
                .replacementAudioTracks(List.of(2))
                .build());
  }

  @Test
  @DisplayName(
      "Should plan a rendition for a track that ends a segment after the video when the video is"
          + " encoded")
  void shouldPlanARenditionForATrackThatEndsASegmentAfterTheVideoWhenTheVideoIsEncoded() {
    var session =
        rig.createSession(
            scannedFileWhoseFrenchTrackEndsASegmentAfterTheVideo()
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY));

    assertThat(plannedAudio(session).renditions())
        .containsExactly(Delivered.copied(1, "ac3", 6), Delivered.copied(2, "ac3", 6));
  }

  private static AudioSessionRig.SessionRequest.SessionRequestBuilder
      scannedFileWhoseFrenchTrackEndsASegmentAfterTheVideo() {
    return sessionWith(
            english("ac3", SURROUND)
                .isDefault(true)
                .endTime(Optional.of(MEDIA_END.minusSeconds(1))),
            track("fre", "ac3", SURROUND).endTime(Optional.of(MEDIA_END)))
        .videoEnd(Optional.of(A_SEGMENT_BEFORE_THE_END))
        .probe(endingAt(MEDIA_END))
        .scannedEnds(true)
        .declaration(declaring(upTo(AudioCodec.AC3, 6)));
  }

  private static AudioSessionRig.SessionRequest.SessionRequestBuilder fileWhoseFrenchTrackEndsAt(
      Duration frenchEnd) {
    return sessionWith(
            english("ac3", SURROUND)
                .isDefault(true)
                .endTime(Optional.of(END_OF_A_SHORT_LAST_SEGMENT)),
            track("fre", "ac3", SURROUND).endTime(Optional.of(frenchEnd)))
        .videoEnd(Optional.of(END_OF_A_SHORT_LAST_SEGMENT))
        .probe(endingAt(END_OF_A_SHORT_LAST_SEGMENT))
        .declaration(declaring(upTo(AudioCodec.AC3, 6)));
  }

  // A keyframe packet scan ends the video and the English default track at the media end, and the
  // French track at 23 s.
  private static AudioSessionRig.SessionRequest.SessionRequestBuilder scannedFileEndingAt(
      Duration mediaEnd) {
    return sessionWith(
            english("ac3", SURROUND).isDefault(true).endTime(Optional.of(mediaEnd)),
            track("fre", "ac3", SURROUND).endTime(Optional.of(FRENCH_END)))
        .videoEnd(Optional.of(mediaEnd))
        .probe(endingAt(mediaEnd))
        .scannedEnds(true)
        .declaration(declaring(upTo(AudioCodec.AC3, 6)));
  }

  private static MediaProbe.MediaProbeBuilder endingAt(Duration duration) {
    return defaultProbeBuilder().duration(duration);
  }

  private void useAHardwareWorkerWithoutAudioRenditionsBeforeALibx264WorkerWithThem() {
    var executor = rig.transcodeExecutor();
    executor.setTargetEncoders(NVENC_WORKER, List.of(h264Nvenc()));
    executor.setTargetEncoders(RENDITIONS_WORKER, List.of(libx264()));
    executor.setExecutionTargets(List.of(NVENC_WORKER, RENDITIONS_WORKER));
    executor.refuseAudioRenditions(NVENC_WORKER);
  }

  private static AudioSessionRig.SessionRequest.SessionRequestBuilder encodedRenditionsSession() {
    return sessionWith(english("aac", STEREO).isDefault(true), track("fre", "aac", STEREO))
        .declaration(declaring())
        .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY);
  }

  private static StreamInfo.StreamInfoBuilder track(
      String language, String codec, TrackLayout layout) {
    return english(codec, layout).language(Optional.of(language));
  }

  private static StreamInfo.StreamInfoBuilder dependentEac3Stereo() {
    return english("eac3", STEREO)
        .audioProperties(Optional.of(marked(STEREO).dependent(true).build()));
  }

  private static StreamInfo.StreamInfoBuilder dtsCore() {
    return english("dts", SURROUND).audioProfile(Optional.of("DTS"));
  }

  private static StreamInfo.StreamInfoBuilder wavPack(String sampleFormat) {
    return track("fre", "wavpack", STEREO)
        .audioProperties(
            Optional.of(marked(STEREO).sampleFormat(Optional.of(sampleFormat)).build()));
  }

  private static StreamInfo.StreamInfoBuilder trueHd(TrackLayout layout) {
    return english("truehd", layout).bitDepth(OptionalInt.of(24));
  }

  private static StreamInfo.StreamInfoBuilder flacWithBlocksOf(int samples, TrackLayout layout) {
    return english("flac", layout)
        .audioProperties(
            Optional.of(
                marked(layout).flacMinimumBlockSizeSamples(OptionalInt.of(samples)).build()));
  }

  private static AudioStreamProperties.AudioStreamPropertiesBuilder marked(TrackLayout layout) {
    return AudioStreamProperties.builder().channelLayout(Optional.of(layout.name()));
  }

  private static PlannedAudio plannedAudio(StreamSession session) {
    var planned = renditionsOf(session);
    return PlannedAudio.builder()
        .defaultTrack(planned.defaultTrackStreamIndex())
        .renditions(delivered(planned))
        .replacementAudioTracks(planned.replacementAudioTrackStreamIndexes())
        .build();
  }

  private static List<Delivered> delivered(SessionAudioDelivery.Renditions planned) {
    return planned.renditions().stream().map(Delivered::of).toList();
  }

  private static Map<Integer, Integer> writtenBitDepths(SessionAudioDelivery.Renditions planned) {
    return planned.renditions().stream()
        .filter(rendition -> rendition.decision().writtenSamples().isPresent())
        .collect(
            Collectors.toMap(
                AudioRendition::streamIndex,
                rendition ->
                    rendition
                        .decision()
                        .writtenSamples()
                        .map(WrittenSamples::bitDepth)
                        .orElseThrow()));
  }

  private static Map<Integer, String> encodedLayouts(SessionAudioDelivery.Renditions planned) {
    return planned.renditions().stream()
        .filter(rendition -> rendition.decision().channelLayout().isPresent())
        .collect(
            Collectors.toMap(
                AudioRendition::streamIndex,
                rendition ->
                    rendition
                        .decision()
                        .channelLayout()
                        .map(ChannelLayout::getFfmpegName)
                        .orElseThrow()));
  }

  @Builder
  private record Delivered(
      int streamIndex, @NonNull AudioMode mode, @NonNull String codec, int channels) {

    static Delivered copied(int streamIndex, String codec, int channels) {
      return builder()
          .streamIndex(streamIndex)
          .mode(AudioMode.COPY)
          .codec(codec)
          .channels(channels)
          .build();
    }

    static Delivered encoded(int streamIndex, String codec, int channels) {
      return builder()
          .streamIndex(streamIndex)
          .mode(AudioMode.TRANSCODE)
          .codec(codec)
          .channels(channels)
          .build();
    }

    static Delivered of(AudioRendition rendition) {
      var decision = rendition.decision();
      return builder()
          .streamIndex(rendition.streamIndex())
          .mode(decision.mode())
          .codec(decision.codec())
          .channels(decision.channels())
          .build();
    }
  }

  @Builder
  private record PlannedAudio(
      int defaultTrack,
      @NonNull List<Delivered> renditions,
      @NonNull List<Integer> replacementAudioTracks) {

    // Lombok builder defaults — its generated setters assign them
    @SuppressWarnings("java:S1068")
    private static class PlannedAudioBuilder {
      private List<Integer> replacementAudioTracks = List.of();
    }
  }
}
