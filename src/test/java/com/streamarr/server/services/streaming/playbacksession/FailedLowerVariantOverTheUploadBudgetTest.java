package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.EVERY_ENCODE_FEATURE;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.av1Nvenc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.av1Source;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.clientThatPlaysEveryRange;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.encoder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.h264Nvenc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.hevc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.hevcNvenc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.sessionOf;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.terminalFailure;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.withAnImageTrack;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.x265;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A lower variant fails beside an Auto copy that does not fit the upload budget. The stream session
 * that replaces it plays another encode, or the copy alone when no other can start (ADR 0086).
 */
@Tag("UnitTest")
@DisplayName("Failed Lower Variant Over The Upload Budget Tests")
class FailedLowerVariantOverTheUploadBudgetTest {

  private static final EncodeFormat PQ = EncodeFormat.hdr(VideoRange.PQ);

  private final LowerVariantPlayback server = new LowerVariantPlayback();
  private final PlaybackSessionService playback = server.getPlayback();
  private final StartPlaybackSessionCommand command = server.startAuto(clientThatPlaysEveryRange());

  @BeforeEach
  void leaveNoRoomForACopy() {
    server.startAPlaybackThatLeavesNoRoomForTheNextCopy();
  }

  /** How a lower variant fails for good. */
  enum LowerVariantFailure {
    THE_PLAYER_CANNOT_DECODE_IT,
    THE_WORKERS_OUTPUT_DOES_NOT_MATCH,
    THE_WORKERS_SEGMENT_IS_OVER_THE_CAP,
    THE_HARDWARE_ENCODER_FAILS
  }

  // The worker's software H.264 encoder stays out as well: no software encoder continues a lower
  // variant (ADR 0086).
  @ParameterizedTest
  @EnumSource(LowerVariantFailure.class)
  @DisplayName(
      "Should encode in another codec family when a lower variant fails and the copy alone exceeds"
          + " the upload budget")
  void shouldEncodeInAnotherCodecFamilyWhenALowerVariantFailsAndTheCopyAloneExceedsTheBudget(
      LowerVariantFailure failure) {
    server.letTheWorkerEncodeOnlyWith(h264Nvenc(), encoder("av1", "libsvtav1"));
    letTheWorkerAlsoEncodeH264InSoftware();
    var copy = startACopyBesideLowerVariantsIn("h264");

    var after = failThe720pLowerVariantOf(copy, failure);

    var replacement = sessionOf(after);
    assertThat(replacement.getRegistration()).isNotEqualTo(sessionOf(copy).getRegistration());
    assertThat(replacement.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(replacement.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(after.decisions().getLast().reasons())
        .containsExactly(
            DecisionReason.LOWER_VARIANT_FAILED, DecisionReason.BITRATE_ABOVE_UPLOAD_BUDGET);
    assertThat(after.formatAttemptCount()).isEqualTo(1);
  }

  @ParameterizedTest
  @EnumSource(LowerVariantFailure.class)
  @DisplayName(
      "Should play the copy alone over the upload budget when a lower variant fails and the worker"
          + " encodes no other codec family")
  void shouldPlayTheCopyAloneOverTheBudgetWhenTheWorkerEncodesNoOtherCodecFamily(
      LowerVariantFailure failure) {
    server.letTheWorkerEncodeOnlyWith(h264Nvenc());
    letTheWorkerAlsoEncodeH264InSoftware();
    var copy = startACopyBesideLowerVariantsIn("h264");

    var after = failThe720pLowerVariantOf(copy, failure);

    var copyAlone = sessionOf(after);
    assertThat(copyAlone.getRegistration()).isNotEqualTo(sessionOf(copy).getRegistration());
    assertThat(copyAlone.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(server.listedPlaylists(after)).containsExactly("stream.m3u8");
    assertThat(server.runningVariants(copyAlone.getRegistration()))
        .containsExactly(StreamSession.defaultVariant());
    assertThat(after.decisions().getLast().reasons())
        .containsExactly(DecisionReason.LOWER_VARIANT_FAILED);
    assertThat(after.formatAttemptCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should play the copy alone over the upload budget when a lower variant fails and the encode"
          + " that replaced the copy fails too")
  void shouldPlayTheCopyAloneWhenALowerVariantAndThenTheEncodeThatReplacedTheCopyFail() {
    server.letTheWorkerEncodeOnlyWith(encoder("h264", "libx264"), encoder("av1", "libsvtav1"));
    var copy = startACopyBesideLowerVariantsIn("h264");
    var encode = failThe720pLowerVariantOf(copy, LowerVariantFailure.THE_PLAYER_CANNOT_DECODE_IT);
    assertThat(sessionOf(encode).getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");

    var recovered = server.rejectCurrentFormatAttempt(encode, command);

    assertThat(server.listedPlaylists(recovered)).containsExactly("stream.m3u8");
    assertThat(server.runningVariants(sessionOf(recovered).getRegistration()))
        .containsExactly(StreamSession.defaultVariant());
  }

  // The playback session learns nothing from the lower variant's failure.
  @Test
  @DisplayName(
      "Should encode the failed lower variant's codec family again when the copy alone fails too")
  void shouldEncodeTheFailedLowerVariantsCodecFamilyAgainWhenTheCopyAloneFailsToo() {
    server.letTheWorkerEncodeOnlyWith(encoder("h264", "libx264"));
    var copy = startACopyBesideLowerVariantsIn("h264");
    var copyAlone =
        failThe720pLowerVariantOf(copy, LowerVariantFailure.THE_PLAYER_CANNOT_DECODE_IT);

    var after = server.rejectCurrentFormatAttempt(copyAlone, command);

    var encode = sessionOf(after).getTranscodeDecision();
    assertThat(encode.transcodeMode().copiesVideo()).isFalse();
    assertThat(encode.videoCodecFamily()).isEqualTo("h264");
    assertThat(after.formatAttemptCount()).isEqualTo(2);
  }

  /** A 10-bit copy, whose range and bit depth an H.264 encode cannot keep. */
  enum TenBitCopy {
    HDR10(CompatibleBase.PQ, EncodeFormat.hdr(VideoRange.PQ)),
    HLG(CompatibleBase.HLG, EncodeFormat.hdr(VideoRange.HLG)),
    TEN_BIT_SDR(CompatibleBase.SDR, EncodeFormat.SDR_10_BIT);

    private final CompatibleBase base;
    private final EncodeFormat format;

    TenBitCopy(CompatibleBase base, EncodeFormat format) {
      this.base = base;
      this.format = format;
    }
  }

  @ParameterizedTest
  @EnumSource
  @DisplayName(
      "Should keep the copy's range and bit depth in another codec family when a lower variant fails"
          + " and the copy alone exceeds the upload budget")
  void shouldKeepTheCopysRangeAndBitDepthInAnotherCodecFamilyWhenALowerVariantFails(
      TenBitCopy source) {
    server.letTheWorkerEncodeOnlyWith(
        x265(EVERY_ENCODE_FEATURE), svtAv1(), encoder("h264", "libx264"));
    server.getProbes().setDefaultProbe(hevc(source.base));
    var copy = startACopyBesideLowerVariantsIn("hevc");

    var after = failThe720pLowerVariantOf(copy, LowerVariantFailure.THE_PLAYER_CANNOT_DECODE_IT);

    assertAnEncodePlaysIn("av1", source.format, after);
    assertThat(after.formatChange()).isEmpty();
    assertThat(after.formatChangeCause()).isEmpty();
    assertThat(after.formatAttemptCount()).isEqualTo(1);
  }

  // The codec preference puts the software AV1 encoder before the software H.265 encoder.
  @ParameterizedTest
  @EnumSource
  @DisplayName(
      "Should not repeat a failed lower variant on its codec family's software encoder when its"
          + " hardware encoder fails and another codec family keeps the copy's range and bit depth")
  void shouldNotRepeatAFailedLowerVariantInSoftwareWhenItsHardwareEncoderFails(TenBitCopy source) {
    var h265 = x265(EVERY_ENCODE_FEATURE);
    var h264 = encoder("h264", "libx264");
    server.letTheWorkerEncodeOnlyWith(av1Nvenc(), h265, h264);
    letTheWorkerEncodeInSoftwareWith(svtAv1(), h265, h264);
    server.getProbes().setDefaultProbe(av1Source(source.base, 10));
    var copy = startACopyBesideLowerVariantsIn("av1");

    var after = failThe720pLowerVariantOf(copy, LowerVariantFailure.THE_HARDWARE_ENCODER_FAILS);

    assertAnEncodePlaysIn("hevc", source.format, after);
  }

  @Test
  @DisplayName(
      "Should play the failed lower variant's codec family in 8-bit SDR when its PQ encode fails and"
          + " the worker encodes no other codec family")
  void shouldPlayTheFailedCodecFamilyIn8BitSdrWhenTheWorkerEncodesNoOtherCodecFamily() {
    server.letTheWorkerEncodeOnlyWith(x265(EVERY_ENCODE_FEATURE));
    server.getProbes().setDefaultProbe(hevc(CompatibleBase.PQ));
    var copy = startACopyBesideLowerVariantsIn("hevc");

    var after = failThe720pLowerVariantOf(copy, LowerVariantFailure.THE_PLAYER_CANNOT_DECODE_IT);

    assertAnEncodePlaysIn("hevc", EncodeFormat.SDR_8_BIT, after);
    assertThat(after.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
  }

  // The viewer played this encode, so its failure counts for every codec family (ADR 0086). The
  // burned-in subtitle needs an encode, and the worker still writes PQ in H.265.
  @Test
  @DisplayName(
      "Should keep PQ out of every codec family when the PQ encode that replaced the copy after a"
          + " failed lower variant fails too")
  void shouldKeepPqOutOfEveryCodecFamilyWhenThePqEncodeThatReplacedTheCopyFailsToo() {
    server.letTheWorkerEncodeOnlyWith(
        hevcNvenc(), svtAv1(), encoder("h264", "libx264", Set.of(VideoEncodeFeature.BURN_IN_PGS)));
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    var copy = startACopyBesideLowerVariantsIn("hevc");
    var pq = failThe720pLowerVariantOf(copy, LowerVariantFailure.THE_PLAYER_CANNOT_DECODE_IT);
    assertAnEncodePlaysIn("av1", PQ, pq);
    var copyAlone = server.rejectCurrentFormatAttempt(pq, command);

    var burnedIn = server.switchSubtitle(copyAlone, command, OptionalInt.of(0));

    var encode = sessionOf(server.snapshotOf(burnedIn, command)).getTranscodeDecision();
    assertThat(encode.transcodeMode().copiesVideo()).isFalse();
    assertThat(encode.videoEncodeFormat()).isEqualTo(EncodeFormat.SDR_8_BIT);
  }

  // The failure binds only the stream session that replaces the failed one (ADR 0086).
  @Test
  @DisplayName(
      "Should list the copy's lower variants in PQ H.265 again when the viewer switches the audio"
          + " track after one failed and AV1 replaced the copy")
  void shouldListTheFailedLowerVariantsAgainWhenTheViewerSwitchesTheAudioTrack() {
    server.letTheWorkerEncodeOnlyWith(hevcNvenc(), svtAv1(), encoder("h264", "libx264"));
    server.getWorkers().setDeliversAudioRenditions(true);
    server
        .getProbes()
        .setDefaultProbe(withAFrenchTrackThatOutlastsTheVideo(hevc(CompatibleBase.PQ)));
    var copy = startACopyBesideLowerVariantsIn("hevc");
    var listed = server.listedPlaylists(copy);
    var pq = failThe720pLowerVariantOf(copy, LowerVariantFailure.THE_PLAYER_CANNOT_DECODE_IT);
    assertAnEncodePlaysIn("av1", PQ, pq);

    var french = accepted(playback.switchAudioTrack(toTheFrenchTrackOf(pq)));

    var session = sessionOf(server.snapshotOf(french, command));
    assertThat(session.getTranscodeDecision().lowerVariantEncode())
        .isPresent()
        .isEqualTo(sessionOf(copy).getTranscodeDecision().lowerVariantEncode());
    assertThat(server.listedPlaylists(french)).isEqualTo(listed);
  }

  // H.264 holds only 8 bits, and no other codec family of the worker writes PQ. The software H.265
  // encoder writes PQ, but the failed encode stays out in software too.
  @ParameterizedTest
  @EnumSource(LowerVariantFailure.class)
  @DisplayName(
      "Should name HDR_NOT_KEPT and the upload budget as its cause when a PQ lower variant fails and"
          + " no other codec family writes PQ")
  void shouldNameHdrNotKeptAndItsCauseWhenAPqLowerVariantFailsAndNoOtherCodecFamilyWritesPq(
      LowerVariantFailure failure) {
    var h264 = encoder("h264", "libx264");
    server.letTheWorkerEncodeOnlyWith(hevcNvenc(), h264);
    letTheWorkerEncodeInSoftwareWith(x265(EVERY_ENCODE_FEATURE), h264);
    server.getProbes().setDefaultProbe(hevc(CompatibleBase.PQ));
    var copy = startACopyBesideLowerVariantsIn("hevc");
    assertThat(sessionOf(copy).getVideoRange()).isEqualTo(VideoRange.PQ);

    var after = failThe720pLowerVariantOf(copy, failure);

    assertThat(sessionOf(after).getVideoRange()).isEqualTo(VideoRange.SDR);
    assertThat(after.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(after.formatChangeCause()).contains(new UploadBudgetCause(11));
    assertThat(after.formatAttemptCount()).isEqualTo(1);
  }

  private static void assertAnEncodePlaysIn(
      String codecFamily, EncodeFormat format, PlaybackSessionSnapshot playing) {
    var decision = sessionOf(playing).getTranscodeDecision();
    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.videoCodecFamily()).isEqualTo(codecFamily);
    assertThat(decision.videoEncodeFormat()).isEqualTo(format);
  }

  private static WorkerVerifiedEncoder svtAv1() {
    return encoder("av1", "libsvtav1", EVERY_ENCODE_FEATURE);
  }

  // Only a new stream session plays an audio track that ends after the video.
  private static MediaProbe withAFrenchTrackThatOutlastsTheVideo(MediaProbe source) {
    var end = source.duration();
    var streams = new ArrayList<StreamInfo>();
    for (var stream : ProbeFixture.completeProbe(source).streams()) {
      streams.add(stream.toBuilder().endTime(Optional.of(end)).build());
    }

    streams.add(
        audioStreamBuilder("aac")
            .index(streams.size())
            .channels(OptionalInt.of(2))
            .language(Optional.of("fre"))
            .endTime(Optional.of(end.plusMinutes(1)))
            .build());
    return source.toBuilder().streams(streams).build();
  }

  private SwitchPlaybackAudioTrackCommand toTheFrenchTrackOf(PlaybackSessionSnapshot playing) {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(playing.playbackSessionId())
        .streamSessionId(playing.currentFormatAttempt().streamSessionId())
        .identity(command.identity())
        .selection(new SwitchPlaybackAudioTrackCommand.AtPosition(1))
        .position(Duration.ofSeconds(90))
        .build();
  }

  private void letTheWorkerAlsoEncodeH264InSoftware() {
    letTheWorkerEncodeInSoftwareWith(encoder("h264", "libx264"));
  }

  private void letTheWorkerEncodeInSoftwareWith(WorkerVerifiedEncoder... encoders) {
    server.getWorkers().setTargetSoftwareEncoders(ExecutionTargetId.LOCAL, List.of(encoders));
  }

  private PlaybackSessionSnapshot startACopyBesideLowerVariantsIn(String codecFamily) {
    var copy = accepted(playback.start(command));
    var session = sessionOf(copy);
    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p");
    assertThat(
            session.getTranscodeDecision().lowerVariantDecision().orElseThrow().videoCodecFamily())
        .isEqualTo(codecFamily);
    return copy;
  }

  // The player plays 720p until it fails for good.
  private PlaybackSessionSnapshot failThe720pLowerVariantOf(
      PlaybackSessionSnapshot copy, LowerVariantFailure failure) {
    var registration = sessionOf(copy).getRegistration();
    server.getRig().lifecycle().prepareRequestedVariant(registration, "720p", "720p/segment0.m4s");
    return switch (failure) {
      case THE_PLAYER_CANNOT_DECODE_IT -> server.rejectCurrentFormatAttempt(copy, command);
      case THE_WORKERS_OUTPUT_DOES_NOT_MATCH ->
          failTerminally(copy, TranscodeFailure.OUTPUT_MISMATCH);
      case THE_WORKERS_SEGMENT_IS_OVER_THE_CAP ->
          failTerminally(copy, TranscodeFailure.SEGMENT_CAP_EXCEEDED);
      case THE_HARDWARE_ENCODER_FAILS -> failTheHardwareEncoder(copy);
    };
  }

  private PlaybackSessionSnapshot failTerminally(
      PlaybackSessionSnapshot copy, TranscodeFailure failure) {
    var registration = sessionOf(copy).getRegistration();
    server.getWorkers().failTerminally(registration, "720p", failure);
    playback.onTerminalTranscodeFailure(terminalFailure(registration, "720p", failure));
    return server.snapshotOf(copy, command);
  }

  private PlaybackSessionSnapshot failTheHardwareEncoder(PlaybackSessionSnapshot copy) {
    var registration = sessionOf(copy).getRegistration();
    server.getWorkers().failHardwareEncoder(registration, "720p");
    playback.onRequestedVariantHardwareEncoderFailed(
        RequestedVariantHardwareEncoderFailedEvent.builder()
            .registration(registration)
            .variantLabel("720p")
            .build());
    return server.snapshotOf(copy, command);
  }
}
