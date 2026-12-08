package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.AudioCapabilityEntry;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Which track of the chosen language plays as the stream session's default track (ADR 0043). The
 * candidates rank by the delivery that the server gives each one as the default track.
 *
 * <p>Each file holds H.264 video at stream index 0, which the client copies, then its audio tracks
 * at stream indexes from 1, in the order that a test lists them. Every track is English unless a
 * test names another language, and every declaration holds a stereo AAC entry.
 */
@Tag("UnitTest")
@DisplayName("Default Track Ranking Tests")
class DefaultTrackRankingTest {

  private static final int SAMPLE_RATE = 48_000;
  private static final TrackLayout STEREO = new TrackLayout("stereo", 2);
  private static final TrackLayout SURROUND = new TrackLayout("5.1(side)", 6);
  private static final TrackLayout SEVEN_ONE = new TrackLayout("7.1", 8);
  private static final String TRUEHD_ATMOS = "Dolby TrueHD + Dolby Atmos";
  private static final String EAC3_ATMOS = "Dolby Digital Plus + Dolby Atmos";

  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final FakeTranscodeExecutor transcodeExecutor = new FakeTranscodeExecutor();
  private final FakeMediaFileContainerInfoRepository probeResults =
      new FakeMediaFileContainerInfoRepository();
  private HlsStreamingService service;
  private MediaFile file;

  @BeforeEach
  void setUp() {
    var properties =
        StreamingProperties.builder()
            .maxConcurrentTranscodes(3)
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(Duration.ofSeconds(60))
            .build();
    var segmentStore = new FakeSegmentStore();
    var runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
    var meters = new SimpleMeterRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(runtimeRegistry)
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .build();
    service =
        HlsStreamingService.builder()
            .mediaFileRepository(mediaFiles)
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .playbackProbeService(
                playbackProbeServiceBuilder(probeResults)
                    .eventPublisher(new CapturingEventPublisher())
                    .build())
            .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(new FakePlaybackAuthorityGate())
            .runtimeRegistry(runtimeRegistry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .meterRegistry(meters)
            .languagePreferences((_, _) -> List.of())
            .build();
    file =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/test.mkv")
                .filename("test.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(1_000_000L)
                .build());
  }

  // #503: the TrueHD track's best delivery is an E-AC-3 5.1 encode, which the AC-3 copy matches in
  // channels, and the flagged stereo AAC copy keeps fewer channels than that encode.
  @ParameterizedTest(name = "{0}")
  @MethodSource("ordersOfAacTrueHdAndAc3")
  @DisplayName(
      "Should copy the AC-3 5.1 track as the default track in every stream order when a flagged"
          + " AAC stereo track and a TrueHD track that only an E-AC-3 5.1 encode reaches share its"
          + " language")
  void shouldCopyTheAc3TrackInEveryStreamOrderWhenAFlaggedAacTrackAndATrueHdTrackShareItsLanguage(
      List<OrderedTrack> order) {
    var session =
        createSession(
            sessionWith(order.stream().map(OrderedTrack::track).toList())
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.EAC3, 6))));

    assertDefaultTrack(
        session, order.indexOf(OrderedTrack.AC3_SURROUND) + 1, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName(
      "Should copy the AC-3 5.1 track as the default track when the TrueHD 5.1 default track would"
          + " be encoded to AC-3 5.1")
  void shouldCopyTheAc3TrackAsTheDefaultTrackWhenTheTrueHdDefaultTrackWouldBeEncodedToAc3() {
    var session =
        createSession(
            sessionWith(trueHd(SURROUND).isDefault(true), english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName(
      "Should encode the TrueHD 5.1 default track to AC-3 5.1 when the other AC-3 track is stereo")
  void shouldEncodeTheTrueHdDefaultTrackToAc3WhenTheOtherAc3TrackIsStereo() {
    var session =
        createSession(
            sessionWith(trueHd(SURROUND).isDefault(true), english("ac3", STEREO))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 1, Delivery.encoded("ac3", 6));
  }

  @Test
  @DisplayName(
      "Should encode the TrueHD 5.1 default track to FLAC when a FLAC entry accepts 6 channels"
          + " beside a copyable AC-3 5.1 track")
  void shouldEncodeTheTrueHdDefaultTrackToFlacWhenAFlacEntryAccepts6Channels() {
    var session =
        createSession(
            sessionWith(trueHd(SURROUND).isDefault(true), english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.FLAC, 6))));

    assertDefaultTrack(session, 1, Delivery.encoded("flac", 6));
  }

  // #503: a FLAC downmix of a lossless track ranks as a FLAC encode of a lossless track, so only
  // without FLAC does the AC-3 copy match the TrueHD track's E-AC-3 5.1 encode and win.
  @ParameterizedTest(name = "{0}")
  @MethodSource("flacMaximumsBesideATrueHd71Track")
  @DisplayName(
      "Should rank a FLAC encode of the TrueHD 7.1 default track above a copy of an AC-3 5.1 track"
          + " when a FLAC entry accepts the TrueHD track")
  void shouldRankAFlacEncodeOfTheTrueHdDefaultTrackAboveAnAc3CopyWhenAFlacEntryAcceptsIt(
      FlacMaximumCase flacCase) {
    var entries = new ArrayList<>(List.of(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.EAC3, 6)));
    flacCase.flacMaximum().ifPresent(maximum -> entries.add(upTo(AudioCodec.FLAC, maximum)));

    var session =
        createSession(
            sessionWith(trueHd(SEVEN_ONE).isDefault(true), english("ac3", SURROUND))
                .declaration(declaring(entries.toArray(AudioCapabilityEntry[]::new))));

    assertDefaultTrack(session, flacCase.streamIndex(), flacCase.delivery());
  }

  @Test
  @DisplayName(
      "Should copy a FLAC 5.1 track as the default track when the TrueHD 7.1 default track would be"
          + " encoded to FLAC 7.1")
  void shouldCopyAFlacTrackAsTheDefaultTrackWhenTheTrueHdDefaultTrackWouldBeEncodedToFlac() {
    var session =
        createSession(
            sessionWith(trueHd(SEVEN_ONE).isDefault(true), english("flac", SURROUND))
                .declaration(declaring(upTo(AudioCodec.FLAC, 8))));

    assertDefaultTrack(session, 2, Delivery.copied("flac", 6));
  }

  // A FLAC encode of DTS core adds no lossy generation, but it is not a FLAC encode of a lossless
  // track, so it ranks as a lossy encode.
  @Test
  @DisplayName(
      "Should copy the AC-3 5.1 track as the default track when the DTS core 5.1 default track"
          + " would be encoded to FLAC")
  void shouldCopyTheAc3TrackAsTheDefaultTrackWhenTheDtsCoreDefaultTrackWouldBeEncodedToFlac() {
    var session =
        createSession(
            sessionWith(dts(SURROUND, "DTS").isDefault(true), english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.FLAC, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName(
      "Should encode the DTS-HD MA 5.1 default track to FLAC when a copyable AC-3 5.1 track shares"
          + " its language")
  void shouldEncodeTheDtsHdMaDefaultTrackToFlacWhenACopyableAc3TrackSharesItsLanguage() {
    var session =
        createSession(
            sessionWith(dts(SURROUND, "DTS-HD MA").isDefault(true), english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.FLAC, 6))));

    assertDefaultTrack(session, 1, Delivery.encoded("flac", 6));
  }

  @Test
  @DisplayName(
      "Should encode the DTS core 5.1 default track to FLAC when the only other track is an AAC"
          + " stereo copy")
  void shouldEncodeTheDtsCoreDefaultTrackToFlacWhenTheOnlyOtherTrackIsAnAacStereoCopy() {
    var session =
        createSession(
            sessionWith(dts(SURROUND, "DTS").isDefault(true), english("aac", STEREO))
                .declaration(declaring(upTo(AudioCodec.FLAC, 6))));

    assertDefaultTrack(session, 1, Delivery.encoded("flac", 6));
  }

  @Test
  @DisplayName(
      "Should copy the E-AC-3 track with Atmos as the default track when the best candidate is a"
          + " FLAC encode of TrueHD with Atmos")
  void shouldCopyTheEac3TrackWithAtmosWhenTheBestCandidateIsAFlacEncodeOfTrueHdWithAtmos() {
    var session =
        createSession(
            sessionWith(
                    trueHd(SEVEN_ONE).audioProfile(Optional.of(TRUEHD_ATMOS)).isDefault(true),
                    english("eac3", SURROUND).audioProfile(Optional.of(EAC3_ATMOS)))
                .declaration(declaring(upTo(AudioCodec.EAC3, 6), upTo(AudioCodec.FLAC, 8))));

    assertDefaultTrack(session, 2, Delivery.copied("eac3", 6));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksOutsideTheAtmosException")
  @DisplayName(
      "Should encode the TrueHD 7.1 default track to FLAC 7.1 when no E-AC-3 copy with Atmos in its"
          + " language outranks it")
  void shouldEncodeTheTrueHdDefaultTrackToFlacWhenNoEac3CopyWithAtmosInItsLanguageOutranksIt(
      AtmosCase atmosCase) {
    var session =
        createSession(
            sessionWith(atmosCase.trueHd().get().isDefault(true), atmosCase.eac3().get())
                .declaration(atmosCase.declaration()));

    assertDefaultTrack(session, 1, Delivery.encoded("flac", 8));
  }

  // The tie goes to the default track before more channels decide it.
  @Test
  @DisplayName(
      "Should keep the flagged default track when another track of the same delivery has more"
          + " channels")
  void shouldKeepTheFlaggedDefaultTrackWhenAnotherTrackOfTheSameDeliveryHasMoreChannels() {
    var session =
        createSession(
            sessionWith(english("ac3", SURROUND), english("ac3", STEREO).isDefault(true))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 2));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("ordersOfTwoFlacCopiesBesideAFlaggedAacTrack")
  @DisplayName(
      "Should copy the FLAC track with more channels when two FLAC copies tie above the flagged"
          + " default track")
  void shouldCopyTheFlacTrackWithMoreChannelsWhenTwoFlacCopiesTieAboveTheFlaggedDefaultTrack(
      List<OrderedTrack> order) {
    var session =
        createSession(
            sessionWith(order.stream().map(OrderedTrack::track).toList())
                .declaration(declaring(upTo(AudioCodec.FLAC, 8))));

    assertDefaultTrack(
        session, order.indexOf(OrderedTrack.FLAC_SURROUND) + 1, Delivery.copied("flac", 6));
  }

  @Test
  @DisplayName(
      "Should copy the first FLAC track in stream order when two FLAC copies with the same channels"
          + " tie above the flagged default track")
  void shouldCopyTheFirstFlacTrackInStreamOrderWhenTwoFlacCopiesWithTheSameChannelsTie() {
    var session =
        createSession(
            sessionWith(
                    english("aac", STEREO).isDefault(true),
                    english("flac", SURROUND),
                    english("flac", SURROUND))
                .declaration(declaring(upTo(AudioCodec.FLAC, 8))));

    assertDefaultTrack(session, 2, Delivery.copied("flac", 6));
  }

  @Test
  @DisplayName(
      "Should rank only the tracks in the requested language when a track in another language"
          + " would deliver better")
  void
      shouldRankOnlyTheTracksInTheRequestedLanguageWhenATrackInAnotherLanguageWouldDeliverBetter() {
    var session =
        createSession(
            sessionWith(
                    english("flac", SURROUND).isDefault(true),
                    english("aac", STEREO).language(Optional.of("fre")),
                    trueHd(SURROUND).language(Optional.of("fre")))
                .declaration(declaring(upTo(AudioCodec.FLAC, 8)))
                .options(
                    StreamingOptions.builder()
                        .quality(VideoQuality.AUTO)
                        .audioLanguage(Language.FR)));

    assertDefaultTrack(session, 3, Delivery.encoded("flac", 6));
  }

  @Test
  @DisplayName(
      "Should rank only the default track's language when no language is requested and a track in"
          + " another language would deliver better")
  void shouldRankOnlyTheDefaultTracksLanguageWhenNoLanguageIsRequested() {
    var session =
        createSession(
            sessionWith(
                    english("aac", STEREO).isDefault(true),
                    english("flac", SURROUND).language(Optional.of("jpn")))
                .declaration(declaring(upTo(AudioCodec.FLAC, 8))));

    assertDefaultTrack(session, 1, Delivery.copied("aac", 2));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksThatAreNeverCandidates")
  @DisplayName(
      "Should keep the flagged default track when a marked track in its language would deliver"
          + " better")
  void shouldKeepTheFlaggedDefaultTrackWhenAMarkedTrackInItsLanguageWouldDeliverBetter(
      MarkedTrack marked) {
    var session =
        createSession(
            sessionWith(english("aac", STEREO).isDefault(true), marked.track().get())
                .declaration(declaring(upTo(AudioCodec.FLAC, 8))));

    assertDefaultTrack(session, 1, Delivery.copied("aac", 2));
  }

  // ADR 0043: a track that the viewer chose plays without the ranking.
  @Test
  @DisplayName(
      "Should play the track that the viewer chose when another track in its language ranks above"
          + " it")
  void shouldPlayTheTrackThatTheViewerChoseWhenAnotherTrackInItsLanguageRanksAboveIt() {
    var session =
        createSession(
            sessionWith(english("ac3", SURROUND).isDefault(true), trueHd(SEVEN_ONE))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.EAC3, 6)))
                .audioTrackPosition(OptionalInt.of(1)));

    assertDefaultTrack(session, 2, Delivery.encoded("eac3", 6));
  }

  @Test
  @DisplayName(
      "Should encode the AC-3 track as the default track when the flagged default track's codec is"
          + " unknown")
  void shouldEncodeTheAc3TrackAsTheDefaultTrackWhenTheFlaggedDefaultTracksCodecIsUnknown() {
    var unknownCodec = english("ac3", STEREO).codec(Optional.empty()).codecString(Optional.empty());
    var session =
        createSession(
            sessionWith(english("ac3", SURROUND), unknownCodec.isDefault(true))
                .declaration(declaring()));

    assertDefaultTrack(session, 1, Delivery.encoded("aac", 2));
  }

  @Test
  @DisplayName(
      "Should direct-play the flagged default track when a lossless track would rank above it over"
          + " HLS")
  void shouldDirectPlayTheFlaggedDefaultTrackWhenALosslessTrackWouldRankAboveItOverHls() {
    var matroska = List.of(SourceContainer.MATROSKA);
    var declaration =
        ClientCapabilityDeclaration.builder()
            .video(List.of(h264EntryBuilder().directPlayContainers(matroska).build()))
            .audio(
                List.of(
                    aacEntryBuilder().directPlayContainers(matroska).build(),
                    audioEntryBuilder(AudioCodec.FLAC)
                        .maxChannels(8)
                        .directPlayContainers(matroska)
                        .build()))
            .selectsAudioTrackInDirectPlay(true)
            .build();

    var session =
        createSession(
            sessionWith(english("aac", STEREO).isDefault(true), english("flac", SURROUND))
                .probe(directPlayableProbeBuilder())
                .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL))
                .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
                .declaration(declaration));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getDirectPlayAudioTrackPosition()).hasValue(0);
  }

  @Test
  @DisplayName("Should play the main track when a commentary track is flagged default beside it")
  void shouldPlayTheMainTrackWhenACommentaryTrackIsFlaggedDefaultBesideIt() {
    var session =
        createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).comment(Optional.of(true)),
                    english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName("Should play the first commentary track when the file holds only commentary tracks")
  void shouldPlayTheFirstCommentaryTrackWhenTheFileHoldsOnlyCommentaryTracks() {
    var session =
        createSession(
            sessionWith(
                    english("ac3", STEREO).comment(Optional.of(true)),
                    english("ac3", SURROUND).comment(Optional.of(true)))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 1, Delivery.copied("ac3", 2));
  }

  @Test
  @DisplayName("Should pass over a track titled English (DVS) when it is flagged default")
  void shouldPassOverATrackTitledEnglishDvsWhenItIsFlaggedDefault() {
    var session =
        createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).title(Optional.of("English (DVS)")),
                    english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName("Should play a track titled Director's Cut when it is flagged default")
  void shouldPlayATrackTitledDirectorsCutWhenItIsFlaggedDefault() {
    var session =
        createSession(
            sessionWith(
                    english("ac3", SURROUND),
                    english("ac3", SURROUND).isDefault(true).title(Optional.of("Director's Cut")))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 6));
  }

  static Stream<List<OrderedTrack>> ordersOfAacTrueHdAndAc3() {
    var aac = OrderedTrack.FLAGGED_AAC_STEREO;
    var trueHd = OrderedTrack.TRUEHD_SEVEN_ONE;
    var ac3 = OrderedTrack.AC3_SURROUND;
    return Stream.of(
        List.of(aac, trueHd, ac3),
        List.of(aac, ac3, trueHd),
        List.of(trueHd, aac, ac3),
        List.of(trueHd, ac3, aac),
        List.of(ac3, aac, trueHd),
        List.of(ac3, trueHd, aac));
  }

  static Stream<List<OrderedTrack>> ordersOfTwoFlacCopiesBesideAFlaggedAacTrack() {
    var aac = OrderedTrack.FLAGGED_AAC_STEREO;
    return Stream.of(
        List.of(aac, OrderedTrack.FLAC_STEREO, OrderedTrack.FLAC_SURROUND),
        List.of(aac, OrderedTrack.FLAC_SURROUND, OrderedTrack.FLAC_STEREO));
  }

  // #503 and ADR 0115: a 7.1 track goes to FLAC 7.1 under an entry of 8 channels, to FLAC 5.1
  // under an entry of 6 or 7, and to E-AC-3 5.1 under a smaller entry or none.
  static Stream<FlacMaximumCase> flacMaximumsBesideATrueHd71Track() {
    return Stream.of(
        FlacMaximumCase.builder()
            .flacMaximum(OptionalInt.of(8))
            .streamIndex(1)
            .delivery(Delivery.encoded("flac", 8))
            .build(),
        FlacMaximumCase.builder()
            .flacMaximum(OptionalInt.of(7))
            .streamIndex(1)
            .delivery(Delivery.encoded("flac", 6))
            .build(),
        FlacMaximumCase.builder()
            .flacMaximum(OptionalInt.of(6))
            .streamIndex(1)
            .delivery(Delivery.encoded("flac", 6))
            .build(),
        FlacMaximumCase.builder()
            .flacMaximum(OptionalInt.of(5))
            .streamIndex(2)
            .delivery(Delivery.copied("ac3", 6))
            .build(),
        FlacMaximumCase.builder()
            .flacMaximum(OptionalInt.empty())
            .streamIndex(2)
            .delivery(Delivery.copied("ac3", 6))
            .build());
  }

  static Stream<AtmosCase> tracksOutsideTheAtmosException() {
    var trueHdWithAtmos = trueHd(SEVEN_ONE).audioProfile(Optional.of(TRUEHD_ATMOS));
    var eac3WithAtmos = english("eac3", SURROUND).audioProfile(Optional.of(EAC3_ATMOS));
    var copiesEac3 = declaring(upTo(AudioCodec.EAC3, 6), upTo(AudioCodec.FLAC, 8));
    return Stream.of(
        AtmosCase.builder()
            .scenario("the E-AC-3 track with Atmos in another language")
            .trueHd(() -> trueHdWithAtmos.build().toBuilder())
            .eac3(() -> eac3WithAtmos.build().toBuilder().language(Optional.of("fre")))
            .declaration(copiesEac3)
            .build(),
        AtmosCase.builder()
            .scenario("an E-AC-3 track without Atmos")
            .trueHd(() -> trueHdWithAtmos.build().toBuilder())
            .eac3(() -> english("eac3", SURROUND))
            .declaration(copiesEac3)
            .build(),
        AtmosCase.builder()
            .scenario("a TrueHD track without Atmos")
            .trueHd(() -> trueHd(SEVEN_ONE))
            .eac3(() -> eac3WithAtmos.build().toBuilder())
            .declaration(copiesEac3)
            .build(),
        AtmosCase.builder()
            .scenario(
                "an E-AC-3 track with Atmos that the declaration does not let the server copy")
            .trueHd(() -> trueHdWithAtmos.build().toBuilder())
            .eac3(() -> eac3WithAtmos.build().toBuilder())
            .declaration(declaring(upTo(AudioCodec.FLAC, 8)))
            .build());
  }

  // ADR 0043: a commentary, an audio description, a music-and-effects track and a dependent track
  // are never candidates while another track remains, whether a flag or a word marks them.
  static Stream<MarkedTrack> tracksThatAreNeverCandidates() {
    return Stream.of(
        new MarkedTrack(
            "a commentary flag", () -> english("flac", SURROUND).comment(Optional.of(true))),
        new MarkedTrack(
            "a commentary title",
            () -> english("flac", SURROUND).title(Optional.of("Director's Commentary"))),
        new MarkedTrack(
            "an audio description flag",
            () ->
                english("flac", SURROUND)
                    .audioProperties(
                        Optional.of(surroundProperties().visualImpaired(true).build()))),
        new MarkedTrack(
            "a music-and-effects flag",
            () ->
                english("flac", SURROUND)
                    .audioProperties(Optional.of(surroundProperties().cleanEffects(true).build()))),
        new MarkedTrack(
            "a dependent track",
            () ->
                english("flac", SURROUND)
                    .audioProperties(Optional.of(surroundProperties().dependent(true).build()))));
  }

  private StreamSession createSession(SessionRequest.SessionRequestBuilder requestBuilder) {
    var request = requestBuilder.build();
    var probe = request.probe();
    var video = ProbeFixture.videoStreamBuilder(probe.build()).build();
    var streams = new ArrayList<StreamInfo>(List.of(video));
    for (var track : request.tracks()) {
      streams.add(track.index(video.index() + streams.size()).build());
    }

    probeResults.setDefaultOutcome(ProbeFixture.completeProbe(probe.streams(streams).build()));
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
                .options(request.options().build())
                .capabilityDeclaration(request.declaration())
                .videoFormatConstraint(request.videoFormatConstraint())
                .audioTrackPosition(request.audioTrackPosition())
                .build()));
  }

  private static SessionRequest.SessionRequestBuilder sessionWith(
      StreamInfo.StreamInfoBuilder... tracks) {
    return sessionWith(List.of(tracks));
  }

  private static SessionRequest.SessionRequestBuilder sessionWith(
      List<StreamInfo.StreamInfoBuilder> tracks) {
    return SessionRequest.builder().tracks(tracks);
  }

  private void assertDefaultTrack(StreamSession session, int streamIndex, Delivery delivery) {
    var decision = session.getTranscodeDecision();
    assertThat(decision.audioStreamIndex()).hasValue(streamIndex);
    var audio =
        transcodeExecutor.getStartedRequests().getFirst().transcodeDecision().audioDecision();
    assertThat(audio)
        .extracting(AudioDecision::mode, AudioDecision::codec, AudioDecision::channels)
        .containsExactly(delivery.mode(), delivery.codec(), delivery.channels());
  }

  // A 48 kHz English track, its layout as probe version 7 stores it.
  private static StreamInfo.StreamInfoBuilder english(String codec, TrackLayout layout) {
    return ProbeFixture.audioStreamBuilder(codec)
        .language(Optional.of("eng"))
        .channels(OptionalInt.of(layout.channels()))
        .sampleRate(OptionalInt.of(SAMPLE_RATE))
        .audioProperties(
            Optional.of(
                AudioStreamProperties.builder().channelLayout(Optional.of(layout.name())).build()));
  }

  private static MediaProbe.MediaProbeBuilder directPlayableProbeBuilder() {
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .streamIndex(0)
            .videoProperties(
                Optional.of(VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()))
            .build();
    return defaultProbeBuilder()
        .containerFormat(Optional.of("matroska,webm"))
        .videoPlaybackFacts(Optional.of(facts));
  }

  private static StreamInfo.StreamInfoBuilder trueHd(TrackLayout layout) {
    return english("truehd", layout).bitDepth(OptionalInt.of(24));
  }

  private static StreamInfo.StreamInfoBuilder dts(TrackLayout layout, String profile) {
    return english("dts", layout).audioProfile(Optional.of(profile));
  }

  private static AudioStreamProperties.AudioStreamPropertiesBuilder surroundProperties() {
    return AudioStreamProperties.builder().channelLayout(Optional.of(SURROUND.name()));
  }

  private static ClientCapabilityDeclaration declaring(AudioCapabilityEntry... entries) {
    return defaultDeclarationBuilder()
        .audio(Stream.concat(Stream.of(aacEntryBuilder().build()), Stream.of(entries)).toList())
        .build();
  }

  private static AudioCapabilityEntry upTo(AudioCodec codec, int maxChannels) {
    return audioEntryBuilder(codec).maxChannels(maxChannels).build();
  }

  private record TrackLayout(@NonNull String name, int channels) {}

  private record Delivery(@NonNull AudioMode mode, @NonNull String codec, int channels) {

    static Delivery copied(String codec, int channels) {
      return new Delivery(AudioMode.COPY, codec, channels);
    }

    static Delivery encoded(String codec, int channels) {
      return new Delivery(AudioMode.TRANSCODE, codec, channels);
    }
  }

  enum OrderedTrack {
    FLAGGED_AAC_STEREO,
    TRUEHD_SEVEN_ONE,
    AC3_SURROUND,
    FLAC_STEREO,
    FLAC_SURROUND;

    StreamInfo.StreamInfoBuilder track() {
      return switch (this) {
        case FLAGGED_AAC_STEREO -> english("aac", STEREO).isDefault(true);
        case TRUEHD_SEVEN_ONE -> trueHd(SEVEN_ONE);
        case AC3_SURROUND -> english("ac3", SURROUND);
        case FLAC_STEREO -> english("flac", STEREO);
        case FLAC_SURROUND -> english("flac", SURROUND);
      };
    }
  }

  @Builder
  private record SessionRequest(
      @NonNull MediaProbe.MediaProbeBuilder probe,
      @NonNull List<StreamInfo.StreamInfoBuilder> tracks,
      @NonNull ClientCapabilityDeclaration declaration,
      @NonNull StreamingOptions.StreamingOptionsBuilder options,
      @NonNull VideoFormatConstraint videoFormatConstraint,
      @NonNull OptionalInt audioTrackPosition) {

    // Lombok builder defaults — its generated setters assign them
    @SuppressWarnings("java:S1068")
    private static class SessionRequestBuilder {
      private MediaProbe.MediaProbeBuilder probe = defaultProbeBuilder();
      private StreamingOptions.StreamingOptionsBuilder options =
          StreamingOptions.builder().quality(VideoQuality.AUTO);
      private VideoFormatConstraint videoFormatConstraint = VideoFormatConstraint.COPY_OR_ENCODE;
      private OptionalInt audioTrackPosition = OptionalInt.empty();
    }
  }

  @Builder
  private record FlacMaximumCase(
      @NonNull OptionalInt flacMaximum, int streamIndex, @NonNull Delivery delivery) {

    @Override
    public String toString() {
      return flacMaximum.isPresent()
          ? "a FLAC entry of " + flacMaximum.getAsInt() + " channels"
          : "no FLAC entry";
    }
  }

  @Builder
  private record AtmosCase(
      @NonNull String scenario,
      @NonNull Supplier<StreamInfo.StreamInfoBuilder> trueHd,
      @NonNull Supplier<StreamInfo.StreamInfoBuilder> eac3,
      @NonNull ClientCapabilityDeclaration declaration) {

    @Override
    public String toString() {
      return scenario;
    }
  }

  private record MarkedTrack(
      @NonNull String scenario, @NonNull Supplier<StreamInfo.StreamInfoBuilder> track) {

    @Override
    public String toString() {
      return scenario;
    }
  }
}
