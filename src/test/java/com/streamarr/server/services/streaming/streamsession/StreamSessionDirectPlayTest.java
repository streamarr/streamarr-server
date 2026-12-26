package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.directPlayDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeWithAudioIn;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlayCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoSampleEntry;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Direct Play Tests")
class StreamSessionDirectPlayTest {

  private MutexFactory<StreamSessionRegistration> sessionMutex = new MutexFactory<>();
  private final StreamSessionServiceRig rig =
      StreamSessionServiceRig.builder().sessionMutex(sessionMutex).build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry = rig.runtimeRegistry();
  private StreamSessionService service = rig.service();

  @Test
  @DisplayName(
      "Should refuse an HLS request without touching last access when the session direct-plays")
  void shouldRefuseHlsRequestWithoutTouchingLastAccessWhenSessionDirectPlays() {
    var session = directPlaySessionBuilder().build();
    var lastAccessedAt = Instant.now().minus(Duration.ofHours(1));
    session.setLastAccessedAt(lastAccessedAt);
    runtimeRegistry.register(session);

    var access = service.accessSession(requestFor(session, StreamDelivery.HLS));

    assertThat(access).isEqualTo(new StreamSessionAccess.Refused());
    assertThat(session.getLastAccessedAt()).isEqualTo(lastAccessedAt);
  }

  @Test
  @DisplayName("Should refuse a direct-play request when the session delivers HLS")
  void shouldRefuseDirectPlayRequestWhenSessionDeliversHls() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    var access = service.accessSession(requestFor(session, StreamDelivery.DIRECT_PLAY));

    assertThat(access).isEqualTo(new StreamSessionAccess.Refused());
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName("Should grant a request for either delivery when the stream session has one of them")
  void shouldGrantARequestForEitherDeliveryWhenTheStreamSessionHasOneOfThem(
      StreamDelivery delivery) {
    var session = defaultSessionBuilder().delivery(delivery).build();
    runtimeRegistry.register(session);
    var request =
        PlaybackRequest.builder()
            .streamSessionId(session.getStreamSessionId())
            .identity(identityFor(session.getAuthority()))
            .deliveries(Set.of(StreamDelivery.values()))
            .build();

    assertThat(service.accessSession(request)).isEqualTo(new StreamSessionAccess.Granted(session));
  }

  @Test
  @DisplayName("Should touch last access when a direct-play request reads a direct-play session")
  void shouldTouchLastAccessWhenDirectPlayRequestReadsDirectPlaySession() {
    var session = directPlaySessionBuilder().build();
    var lastAccessedAt = Instant.now().minus(Duration.ofHours(1));
    session.setLastAccessedAt(lastAccessedAt);
    runtimeRegistry.register(session);

    var access = service.accessSession(requestFor(session, StreamDelivery.DIRECT_PLAY));

    assertThat(access).isEqualTo(new StreamSessionAccess.Granted(session));
    assertThat(session.getLastAccessedAt()).isAfter(lastAccessedAt);
  }

  @Test
  @DisplayName("Should start direct play without a connected worker when Original covers the file")
  void shouldStartDirectPlayWithoutAConnectedWorkerWhenOriginalCoversTheFile() {
    probeResults.setDefaultProbe(directPlayableProbeBuilder().build());
    transcodeExecutor.setHealthy(false);
    var file = seedMediaFile();

    var session = accepted(service.createSession(directPlayCommand(file.getId()).build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getSourceContainer()).contains(SourceContainer.MATROSKA);
    assertThat(session.getSourcePath()).isEqualTo(Path.of("/media/movies/test.mkv"));
    assertThat(session.getVariants()).isEmpty();
    assertThat(runtimeRegistry.findById(session.getStreamSessionId())).contains(session);
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // Two starts with one identifier: the restart's registration must not replace the first start.
  @Test
  @DisplayName("Should preserve direct play when it finishes before a restart can write")
  void shouldPreserveDirectPlayWhenItFinishesBeforeARestartCanWrite() {
    probeResults.setDefaultProbe(directPlayableProbeBuilder().build());
    var command = directPlayCommand(seedMediaFile().getId()).build();
    var mutex = new PausingMutexFactory();
    sessionMutex = mutex;
    service = serviceWith(transcodeExecutor, runtimeRegistry);
    var directPlay = new AtomicReference<StreamSession>();
    mutex.beforeThisThreadsNextLock(() -> directPlay.set(accepted(service.createSession(command))));
    var restart =
        directPlaySessionBuilder()
            .registration(
                StreamSessionRegistration.forStartOf(command.registration().streamSessionId()))
            .build();

    assertThat(service.startAgain(restart)).isFalse();

    assertThat(directPlay.get().getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(runtimeRegistry.findById(command.registration().streamSessionId()))
        .containsSame(directPlay.get());
  }

  @Test
  @DisplayName("Should refuse direct play when the stream session ID is still in use")
  void shouldRefuseDirectPlayWhenTheStreamSessionIdIsStillInUse() {
    probeResults.setDefaultProbe(directPlayableProbeBuilder().build());
    var commandBuilder = directPlayCommand(seedMediaFile().getId());
    var first = accepted(service.createSession(commandBuilder.build()));
    var id = first.getStreamSessionId();
    var again = commandBuilder.registration(StreamSessionRegistration.forStartOf(id)).build();
    assertThat(first.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);

    assertThatThrownBy(() -> service.createSession(again))
        .isInstanceOf(IllegalStateException.class);

    assertThat(runtimeRegistry.findById(id)).containsSame(first);
  }

  @Test
  @DisplayName("Should start HLS when the format attempt may not direct-play")
  void shouldStartHlsWhenTheFormatAttemptMayNotDirectPlay() {
    probeResults.setDefaultProbe(directPlayableProbeBuilder().build());
    var file = seedMediaFile();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId())
                    .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                    .build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(1);
  }

  @Test
  @DisplayName("Should name why Original plays over HLS when the declaration omits the container")
  void shouldNameWhyOriginalPlaysOverHlsWhenTheDeclarationOmitsTheContainer() {
    probeResults.setDefaultProbe(
        directPlayableProbeBuilder().containerFormat(Optional.of("mpegts")).build());
    var file = seedMediaFile();

    var session = accepted(service.createSession(directPlayCommand(file.getId()).build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getTranscodeDecision().reasons())
        .first()
        .isEqualTo(DecisionReason.DIRECT_PLAY_CONTAINER_NOT_DECLARED);
  }

  @Test
  @DisplayName("Should name no reason when the format attempt may not direct-play")
  void shouldNameNoReasonWhenTheFormatAttemptMayNotDirectPlay() {
    probeResults.setDefaultProbe(
        directPlayableProbeBuilder().containerFormat(Optional.of("avi")).build());
    var file = seedMediaFile();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId())
                    .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                    .build()));

    assertThat(session.getTranscodeDecision().reasons()).isEmpty();
  }

  // ADR 0045: a player that cannot select an audio track in a directly played file plays the
  // file's first audio track, so it direct-plays a file whose chosen audio track is the first.
  @Test
  @DisplayName(
      "Should direct-play several audio tracks when the player cannot select one and the first is"
          + " chosen")
  void shouldDirectPlaySeveralAudioTracksWhenThePlayerCannotSelectOneAndTheFirstIsChosen() {
    probeResults.setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fra"));
    var file = seedMediaFile();
    var declaration = directPlayDeclarationBuilder().selectsAudioTrackInDirectPlay(false).build();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId()).capabilityDeclaration(declaration).build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getDirectPlayAudioTrackPosition()).hasValue(0);
  }

  // ADR 0045: such a player would play the file's first audio track instead of the chosen one, so
  // it plays over HLS from the start.
  @Test
  @DisplayName(
      "Should start HLS with the chosen audio track when the player cannot select one and a later"
          + " track is chosen")
  void shouldStartHlsWithTheChosenAudioTrackWhenThePlayerCannotSelectOneAndALaterTrackIsChosen() {
    probeResults.setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fra"));
    var file = seedMediaFile();
    var declaration = directPlayDeclarationBuilder().selectsAudioTrackInDirectPlay(false).build();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId())
                    .capabilityDeclaration(declaration)
                    .audioTrackPosition(OptionalInt.of(1))
                    .build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getMediaProbe().sessionAudioTrackPosition()).hasValue(1);
  }

  // Chromium and Firefox start on a Matroska file's first audio track whatever its default flags
  // say, so the chosen first track direct-plays although a later track has the default flag.
  @Test
  @DisplayName(
      "Should direct-play a Matroska file's first audio track when the player cannot select one and"
          + " a later track has the default flag")
  void
      shouldDirectPlayAMatroskaFilesFirstAudioTrackWhenThePlayerCannotSelectOneAndALaterTrackHasTheDefaultFlag() {
    probeResults.setDefaultProbe(
        directPlayableProbeWhoseSecondAudioTrackIsTheDefault(directPlayableProbeBuilder()));
    var file = seedMediaFile();
    var declaration = directPlayDeclarationBuilder().selectsAudioTrackInDirectPlay(false).build();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId())
                    .options(englishInOriginal())
                    .capabilityDeclaration(declaration)
                    .build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getDirectPlayAudioTrackPosition()).hasValue(0);
  }

  // In an MP4 file, Chromium starts on the first audio track whose enabled flag is set, which the
  // probe reports as the default flag, and Firefox on the first audio track. When only a later
  // track is enabled, they start on different tracks, so the chosen first track plays over HLS.
  @Test
  @DisplayName(
      "Should start HLS when the player cannot select an audio track and an MP4 file enables only a"
          + " later one")
  void shouldStartHlsWhenThePlayerCannotSelectAnAudioTrackAndAnMp4FileEnablesOnlyALaterOne() {
    probeResults.setDefaultProbe(
        directPlayableProbeWhoseSecondAudioTrackIsTheDefault(directPlayableMp4ProbeBuilder()));
    var file = seedMediaFile();
    var declaration =
        directPlayMp4DeclarationBuilder().selectsAudioTrackInDirectPlay(false).build();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId())
                    .options(englishInOriginal())
                    .capabilityDeclaration(declaration)
                    .build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getMediaProbe().sessionAudioTrackPosition()).hasValue(0);
    assertThat(session.getTranscodeDecision().reasons())
        .containsExactly(DecisionReason.DIRECT_PLAY_AUDIO_TRACK_NOT_SELECTABLE);
  }

  // Chromium plays no audio from an MP4 file whose only enabled track is the video, so the file
  // plays over HLS.
  @Test
  @DisplayName(
      "Should start HLS when the player cannot select an audio track and an MP4 file enables only"
          + " its video track")
  void shouldStartHlsWhenThePlayerCannotSelectAnAudioTrackAndAnMp4FileEnablesOnlyItsVideoTrack() {
    var file = directPlayableMp4ProbeBuilder();
    var video = ProbeFixture.videoStreamBuilder(file.build()).isDefault(true).build();
    var stereo = ProbeFixture.audioStreamBuilder("aac").channels(OptionalInt.of(2));
    var english = stereo.index(1).language(Optional.of("eng")).build();
    var french = stereo.index(2).language(Optional.of("fra")).build();
    probeResults.setDefaultProbe(file.streams(List.of(video, english, french)).build());
    var declaration =
        directPlayMp4DeclarationBuilder().selectsAudioTrackInDirectPlay(false).build();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(seedMediaFile().getId())
                    .options(englishInOriginal())
                    .capabilityDeclaration(declaration)
                    .build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getTranscodeDecision().reasons())
        .containsExactly(DecisionReason.DIRECT_PLAY_AUDIO_TRACK_NOT_SELECTABLE);
  }

  // The HLS format attempt names why it does not direct-play first among its stream decision's
  // reasons, so a playback-data overlay shows that the player cannot select the chosen track.
  @ParameterizedTest(name = "{0}")
  @MethodSource("audioTracksThatANonSelectingPlayerWouldNotStartOn")
  @DisplayName(
      "Should name the unselectable audio track when a player that cannot select one starts HLS")
  void shouldNameTheUnselectableAudioTrackWhenAPlayerThatCannotSelectOneStartsHls(
      String scenario, MediaProbe probe, OptionalInt chosenAudioTrack) {
    probeResults.setDefaultProbe(probe);
    var file = seedMediaFile();
    var declaration = directPlayDeclarationBuilder().selectsAudioTrackInDirectPlay(false).build();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId())
                    .capabilityDeclaration(declaration)
                    .audioTrackPosition(chosenAudioTrack)
                    .build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getTranscodeDecision().reasons())
        .first()
        .isEqualTo(DecisionReason.DIRECT_PLAY_AUDIO_TRACK_NOT_SELECTABLE);
  }

  private static Stream<Arguments> audioTracksThatANonSelectingPlayerWouldNotStartOn() {
    return Stream.of(
        Arguments.of(
            "a later track is chosen",
            directPlayableProbeWithAudioIn("eng", "fra"),
            OptionalInt.of(1)),
        Arguments.of(
            "no language is preferred and the second track is the default",
            directPlayableProbeWhoseSecondAudioTrackIsTheDefault(directPlayableProbeBuilder()),
            OptionalInt.empty()));
  }

  @ParameterizedTest(name = "selects audio track: {0}")
  @CsvSource({"true, DIRECT_PLAY", "false, HLS"})
  @DisplayName(
      "Should decide direct play on the audio track that the session's language chooses when it is"
          + " a later track")
  void shouldDecideDirectPlayOnTheAudioTrackThatTheSessionsLanguageChoosesWhenItIsALaterTrack(
      boolean selectsAudioTrack, StreamDelivery delivery) {
    probeResults.setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fra"));
    var file = seedMediaFile();
    var declaration =
        directPlayDeclarationBuilder().selectsAudioTrackInDirectPlay(selectsAudioTrack).build();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId())
                    .options(
                        StreamingOptions.builder()
                            .quality(VideoQuality.ORIGINAL)
                            .audioLanguage(Language.FR)
                            .build())
                    .capabilityDeclaration(declaration)
                    .build()));

    assertThat(session.getDelivery()).isEqualTo(delivery);
    assertThat(session.getMediaProbe().sessionAudioTrackPosition()).hasValue(1);
  }

  // ADR 0045: a player that selects audio tracks direct-plays a file with several, and selects the
  // audio track that the stream decision names: the track that HLS plays for the same file.
  @Test
  @DisplayName(
      "Should direct-play and name the first audio track when the player selects an audio track")
  void shouldDirectPlayAndNameTheFirstAudioTrackWhenThePlayerSelectsAnAudioTrack() {
    probeResults.setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fra"));
    var file = seedMediaFile();
    var declaration = directPlayDeclarationBuilder().selectsAudioTrackInDirectPlay(true).build();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId()).capabilityDeclaration(declaration).build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getDirectPlayAudioTrackPosition()).hasValue(0);
  }

  @Test
  @DisplayName("Should play the audio track that the request names when the session plays over HLS")
  void shouldPlayTheAudioTrackThatTheRequestNamesWhenTheSessionPlaysOverHls() {
    probeResults.setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fra", "deu"));
    var file = seedMediaFile();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId())
                    .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                    .audioTrackPosition(OptionalInt.of(1))
                    .build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getMediaProbe().audioStreams())
        .first()
        .extracting(StreamInfo::language)
        .isEqualTo(Optional.of("fra"));
    assertThat(session.getMediaProbe().sessionAudioTrackPosition()).hasValue(1);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().audioStreamIndex())
        .isEqualTo(OptionalInt.of(2));
  }

  @Test
  @DisplayName(
      "Should play the audio track the viewer switched to when the session prefers another"
          + " language")
  void shouldPlayTheAudioTrackTheViewerSwitchedToWhenTheSessionPrefersAnotherLanguage() {
    probeResults.setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fra"));
    var file = seedMediaFile();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId())
                    .options(
                        StreamingOptions.builder()
                            .quality(VideoQuality.ORIGINAL)
                            .audioLanguage(Language.EN)
                            .build())
                    .audioTrackPosition(OptionalInt.of(1))
                    .build()));

    assertThat(session.getMediaProbe().sessionAudioTrackPosition()).hasValue(1);
  }

  @Test
  @DisplayName(
      "Should direct-play and name the audio track that the request names when the player selects"
          + " an audio track")
  void shouldDirectPlayAndNameTheAudioTrackThatTheRequestNamesWhenThePlayerSelectsAnAudioTrack() {
    probeResults.setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fra", "deu"));
    var file = seedMediaFile();
    var declaration = directPlayDeclarationBuilder().selectsAudioTrackInDirectPlay(true).build();

    var session =
        accepted(
            service.createSession(
                directPlayCommand(file.getId())
                    .capabilityDeclaration(declaration)
                    .audioTrackPosition(OptionalInt.of(2))
                    .build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getDirectPlayAudioTrackPosition()).hasValue(2);
  }

  private static MediaProbe directPlayableProbeWhoseSecondAudioTrackIsTheDefault(
      MediaProbe.MediaProbeBuilder file) {
    var video = ProbeFixture.videoStreamBuilder(file.build()).build();
    var first =
        ProbeFixture.audioStreamBuilder("aac")
            .index(1)
            .channels(OptionalInt.of(2))
            .language(Optional.of("eng"))
            .build();
    var second =
        ProbeFixture.audioStreamBuilder("aac")
            .index(2)
            .channels(OptionalInt.of(2))
            .language(Optional.of("fra"))
            .isDefault(true)
            .build();
    return file.streams(List.of(video, first, second)).build();
  }

  private static StreamingOptions englishInOriginal() {
    return StreamingOptions.builder()
        .quality(VideoQuality.ORIGINAL)
        .audioLanguage(Language.EN)
        .build();
  }

  // An H.264 MP4 file stored under the avc1 sample entry, as probe version 7 reports it.
  private static MediaProbe.MediaProbeBuilder directPlayableMp4ProbeBuilder() {
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .streamIndex(0)
            .sampleEntry(Optional.of("avc1"))
            .videoProperties(
                Optional.of(VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()))
            .build();
    return defaultProbeBuilder()
        .containerFormat(Optional.of("mov,mp4,m4a,3gp,3g2,mj2"))
        .majorBrand(Optional.of("isom"))
        .audioChannels(OptionalInt.of(2))
        .videoPlaybackFacts(Optional.of(facts));
  }

  private static ClientCapabilityDeclaration.ClientCapabilityDeclarationBuilder
      directPlayMp4DeclarationBuilder() {
    var mp4 = List.of(SourceContainer.MP4);
    return ClientCapabilityDeclaration.builder()
        .video(
            List.of(
                h264EntryBuilder()
                    .directPlayContainers(mp4)
                    .directPlaySampleEntries(List.of(VideoSampleEntry.AVC1))
                    .build()))
        .audio(List.of(aacEntryBuilder().directPlayContainers(mp4).build()));
  }

  private static PlaybackRequest requestFor(StreamSession session, StreamDelivery delivery) {
    return PlaybackRequest.builder()
        .streamSessionId(session.getStreamSessionId())
        .identity(identityFor(session.getAuthority()))
        .delivery(delivery)
        .build();
  }

  private StreamSessionService serviceWith(
      FakeTranscodeExecutor executor, FakeRuntimeStreamSessionRegistry registry) {
    return rig.toBuilder()
        .transcodeExecutor(executor)
        .runtimeRegistry(registry)
        .sessionMutex(sessionMutex)
        .build()
        .service();
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return accepted(
        service.createSession(createStreamSessionCommand(mediaFileId, profileId, options)));
  }
}
