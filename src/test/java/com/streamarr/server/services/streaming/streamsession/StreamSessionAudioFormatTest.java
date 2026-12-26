package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.ProbedCodecFamily.AV1;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.declarationBuilderFor;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Stream Session Audio Format Tests")
class StreamSessionAudioFormatTest {

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final StreamSessionService service = rig.service();

  // ADR 0050: an AAC encode has at most six channels, so a 7.1 track encodes AAC 5.1 at AAC's 5.1
  // bitrate even when the client's AAC entry accepts 8 channels, and the job names that layout.
  @Test
  @DisplayName(
      "Should encode AAC 5.1 and name its layout in the job when the client's AAC entry accepts 8"
          + " channels")
  void shouldEncodeAac51AndNameItsLayoutInTheJobWhenTheClientsAacEntryAccepts8Channels() {
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(
            defaultProbeBuilder()
                .videoCodec("hevc")
                .audioCodec("dts")
                .audioChannels(OptionalInt.of(8))
                .audioChannelLayout(Optional.of("7.1"))
                .build()));
    var declaration =
        defaultDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().maxChannels(8).build()))
            .build();

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .capabilityDeclaration(declaration)
                    .build()));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().audioDecision())
        .isEqualTo(
            AudioDecision.builder()
                .mode(AudioMode.TRANSCODE)
                .codec("aac")
                .channels(6)
                .channelLayout(Optional.of(ChannelLayout.FIVE_POINT_ONE))
                .bitrate(384_000L)
                .build());
    assertThat(playlist).contains("CHANNELS=\"6\"");
  }

  @Test
  @DisplayName("Should downmix stereo audio to mono when the client supports only one channel")
  void shouldDownmixStereoAudioToMonoWhenTheClientSupportsOnlyOneChannel() {
    probeResults.setDefaultProbe(defaultProbeBuilder().audioChannels(OptionalInt.of(2)).build());
    var file = seedMediaFile();
    var declaration =
        declarationBuilderFor(AV1).audio(List.of(aacEntryBuilder().maxChannels(1).build())).build();

    var session = createSession(file.getId(), declaration);

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.FULL_TRANSCODE);
    var audio = session.getTranscodeDecision().audioDecision();
    assertThat(audio.mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(audio.codec()).isEqualTo("aac");
    assertThat(audio.channels()).isEqualTo(1);
    assertThat(audio.bitrate()).isEqualTo(96_000L);
  }

  @Test
  @DisplayName("Should encode E-AC-3 as 5.1 when the source and the client have more channels")
  void shouldEncodeEac3As51WhenTheSourceAndTheClientHaveMoreChannels() {
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(
            defaultProbeBuilder().audioCodec("dts").audioChannels(OptionalInt.of(8)).build()));
    var file = seedMediaFile();
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(8).build()))
            .build();

    var session = createSession(file.getId(), declaration);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token");

    var decision = session.getTranscodeDecision().audioDecision();
    assertThat(decision.codec()).isEqualTo("eac3");
    assertThat(decision.channels()).isEqualTo(6);
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(
            request -> assertThat(request.transcodeDecision().audioDecision()).isEqualTo(decision));
    assertThat(playlist).contains("CHANNELS=\"6\"");
  }

  @ParameterizedTest(name = "{0} source channels")
  @ValueSource(ints = {3, 4})
  @DisplayName(
      "Should encode the audio to stereo when the source has more channels than the client plays")
  void shouldEncodeTheAudioToStereoWhenTheSourceHasMoreChannelsThanTheClientPlays(
      int sourceChannels) {
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(
            defaultProbeBuilder().audioChannels(OptionalInt.of(sourceChannels)).build()));
    var file = seedMediaFile();
    var session = createSession(file.getId(), defaultDeclarationBuilder().build());
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token");

    var decision = session.getTranscodeDecision().audioDecision();
    assertThat(decision.mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(decision.channels()).isEqualTo(2);
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(
            request -> assertThat(request.transcodeDecision().audioDecision()).isEqualTo(decision));
    assertThat(playlist).contains("CHANNELS=\"2\"");
  }

  @Test
  @DisplayName(
      "Should announce stereo for a copied audio track when the probe reports zero channels")
  void shouldAnnounceStereoForACopiedAudioTrackWhenTheProbeReportsZeroChannels() {
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(defaultProbeBuilder().audioChannels(OptionalInt.of(0)).build()));
    var file = seedMediaFile();
    var session = createSession(file.getId(), defaultDeclarationBuilder().build());
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token");

    var decision = session.getTranscodeDecision().audioDecision();
    assertThat(decision.mode()).isEqualTo(AudioMode.COPY);
    assertThat(decision.channels()).isEqualTo(2);
    assertThat(playlist).contains("CHANNELS=\"2\"").doesNotContain("CHANNELS=\"0\"");
  }

  @ParameterizedTest(name = "{0}, encodeVideo={1}")
  @MethodSource("copiedAudioCodecs")
  @DisplayName(
      "Should advertise the copied audio codec in the playlist when the client supports the source"
          + " audio codec")
  void shouldAdvertiseCopiedAudioCodecInPlaylistWhenClientSupportsSourceAudioCodec(
      CopiedAudio copied, boolean encodeVideo) {
    var probe =
        ProbeFixture.completeProbe(
            defaultProbeBuilder()
                .videoCodec(encodeVideo ? "hevc" : "h264")
                .audioCodec(copied.probedCodec())
                .build());
    var audio =
        StreamInfo.builder()
            .index(1)
            .codecType("audio")
            .codec(Optional.of(copied.probedCodec()))
            .codecString(Optional.of(copied.codecString()))
            .channels(OptionalInt.of(2))
            .build();
    probeResults.setDefaultOutcome(
        ProbeOutcome.Success.builder()
            .container(probe.container())
            .streams(
                List.of(
                    probe.streams().getFirst(),
                    audio,
                    ProbeFixture.audioStreamBuilder("aac").index(2).build()))
            .keyframes(probe.keyframes())
            .chosenVideoStream(probe.chosenVideoStream())
            .streamTitlesOmitted(probe.streamTitlesOmitted())
            .build());
    var file = seedMediaFile();
    var declaration =
        defaultDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().build(), audioEntryBuilder(copied.declared()).build()))
            .build();

    var session = createSession(file.getId(), declaration);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token");

    assertThat(session.getTranscodeDecision().audioDecision().mode()).isEqualTo(AudioMode.COPY);
    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(encodeVideo ? TranscodeMode.VIDEO_TRANSCODE : TranscodeMode.REMUX);
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
        .isNotEmpty()
        .allSatisfy(line -> assertThat(line).contains("," + copied.codecString() + "\""));
  }

  // The codec name that the probe stores and the codec string that the copy's playlist carries.
  private static Stream<Arguments> copiedAudioCodecs() {
    var codecs =
        List.of(
            copiedAudio(AudioCodec.AAC).probedCodec("aac").codecString("mp4a.40.2").build(),
            copiedAudio(AudioCodec.AAC).probedCodec("aac").codecString("mp4a.40.5").build(),
            copiedAudio(AudioCodec.AAC).probedCodec("aac").codecString("mp4a.40.29").build(),
            copiedAudio(AudioCodec.AC3).probedCodec("ac3").codecString("ac-3").build(),
            copiedAudio(AudioCodec.EAC3).probedCodec("eac3").codecString("ec-3").build(),
            copiedAudio(AudioCodec.FLAC).probedCodec("flac").codecString("fLaC").build(),
            copiedAudio(AudioCodec.OPUS).probedCodec("opus").codecString("Opus").build(),
            copiedAudio(AudioCodec.ALAC).probedCodec("alac").codecString("alac").build());
    return Stream.of(false, true)
        .flatMap(encodeVideo -> codecs.stream().map(codec -> Arguments.of(codec, encodeVideo)));
  }

  private static CopiedAudio.CopiedAudioBuilder copiedAudio(AudioCodec declared) {
    return CopiedAudio.builder().declared(declared);
  }

  @Builder
  private record CopiedAudio(AudioCodec declared, String probedCodec, String codecString) {}

  @ParameterizedTest(name = "{0}, encodeVideo={1}")
  @CsvSource({
    "mp4a.40.1, false",
    "mp4a.40.3, false",
    "mp4a.40.4, false",
    "mp4a.40.99, false",
    "mp4a.40.1, true",
    "mp4a.40.3, true",
    "mp4a.40.4, true",
    "mp4a.40.99, true"
  })
  @DisplayName("Should encode audio when its AAC object type is outside the plain AAC declaration")
  void shouldEncodeAudioWhenItsAacObjectTypeIsOutsideThePlainAacDeclaration(
      String sourceCodecString, boolean encodeVideo) {
    var probe =
        ProbeFixture.completeProbe(
            defaultProbeBuilder().videoCodec(encodeVideo ? "hevc" : "h264").build());
    var audio =
        ProbeFixture.audioStreamBuilder("aac")
            .index(1)
            .codecString(Optional.of(sourceCodecString))
            .build();
    probeResults.setDefaultOutcome(
        ProbeOutcome.Success.builder()
            .container(probe.container())
            .streams(List.of(probe.streams().getFirst(), audio))
            .keyframes(probe.keyframes())
            .chosenVideoStream(probe.chosenVideoStream())
            .build());
    var file = seedMediaFile();
    var options = StreamingOptions.builder().build();

    var session = createSession(file.getId(), UUID.randomUUID(), options);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token");

    var decision = session.getTranscodeDecision().audioDecision();
    assertThat(decision.mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(decision.codec()).isEqualTo("aac");
    assertThat(decision.hlsCodecString()).isEqualTo("mp4a.40.2");
    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(encodeVideo ? TranscodeMode.FULL_TRANSCODE : TranscodeMode.AUDIO_TRANSCODE);
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(
            request -> assertThat(request.transcodeDecision().audioDecision()).isEqualTo(decision));
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
        .isNotEmpty()
        .allSatisfy(line -> assertThat(line).contains(",mp4a.40.2\""));
  }

  @Test
  @DisplayName(
      "Should encode the first audio stream when its stored codec string is absent and a later"
          + " stream has one")
  void shouldEncodeTheFirstAudioStreamWhenItsStoredCodecStringIsAbsentAndALaterStreamHasOne() {
    var probe = ProbeFixture.completeProbe(defaultProbeBuilder().build());
    var firstAudio =
        ProbeFixture.audioStreamBuilder("ac3")
            .index(1)
            .channels(OptionalInt.of(6))
            .codecString(Optional.empty())
            .build();
    probeResults.setDefaultOutcome(
        ProbeOutcome.Success.builder()
            .container(probe.container())
            .streams(
                List.of(
                    probe.streams().getFirst(),
                    firstAudio,
                    ProbeFixture.audioStreamBuilder("ac3").index(2).build()))
            .keyframes(probe.keyframes())
            .chosenVideoStream(probe.chosenVideoStream())
            .streamTitlesOmitted(probe.streamTitlesOmitted())
            .build());
    var file = seedMediaFile();
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build(),
                    audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build()))
            .build();

    var session = createSession(file.getId(), declaration);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token");

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.AUDIO_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision().codec()).isEqualTo("eac3");
    assertThat(playlist).contains("CODECS=\"avc1.640028,ec-3\"");
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private StreamSession createSession(UUID mediaFileId, ClientCapabilityDeclaration declaration) {
    return rig.createSession(mediaFileId, declaration);
  }
}
