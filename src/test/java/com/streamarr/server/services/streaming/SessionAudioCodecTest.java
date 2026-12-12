package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.HlsStreamingServiceFixture.hlsStreamingServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.AudioCapabilityEntry;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The codec in which a stream session delivers its default audio track (ADR 0043, ADR 0115), as the
 * job that the session starts carries it. Each file holds H.264 video, which the client copies, and
 * one 48 kHz audio track; a FLAC encode counts 65 % of its PCM bitrate.
 */
@Tag("UnitTest")
@DisplayName("Session Audio Codec Tests")
class SessionAudioCodecTest {

  private static final int SAMPLE_RATE = 48_000;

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
        hlsStreamingServiceBuilder()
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

  // 48 kHz × 24 bits × 8 channels is 9,216 kb/s of PCM, which counts 5,990.4 kb/s.
  @Test
  @DisplayName(
      "Should encode a TrueHD 7.1 track to 24-bit FLAC 7.1 when a FLAC entry accepts 8 channels")
  void shouldEncodeATrueHd71TrackTo24BitFlac71WhenAFlacEntryAccepts8Channels() {
    var session =
        createSession(
            sessionFor(track("truehd", "7.1", 8).bitDepth(OptionalInt.of(24)), flacIn71()));

    var audio = jobAudio();
    assertFlacEncode(audio, "7.1", 8);
    assertThat(audio.writtenSamples()).contains(new WrittenSamples(SAMPLE_RATE, 24));
    assertThat(audio.bitrate()).isEqualTo(5_990_400L);
    assertThat(session.getTranscodeDecision().audioDecision()).isEqualTo(audio);
    assertThat(session.getTranscodeDecision().reasons())
        .contains(DecisionReason.AUDIO_CODEC_NOT_DECLARED);
  }

  // A FLAC encode of decoded lossy audio writes 16 bits and adds no second lossy generation. 48 kHz
  // × 16 bits × 6 channels is 4,608 kb/s of PCM, which counts 2,995.2 kb/s.
  @ParameterizedTest(name = "{0}")
  @MethodSource("lossyTracksThatTheClientCannotCopy")
  @DisplayName(
      "Should encode a lossy 5.1 track to 16-bit FLAC 5.1 when the client declares FLAC but not the"
          + " track's codec")
  void shouldEncodeALossy51TrackTo16BitFlac51WhenTheClientDeclaresFlacButNotTheTracksCodec(
      String scenario, StreamInfo.StreamInfoBuilder track) {
    createSession(sessionFor(track, flacIn71()));

    var audio = jobAudio();
    assertFlacEncode(audio, "5.1(side)", 6);
    assertThat(audio.writtenSamples()).contains(new WrittenSamples(SAMPLE_RATE, 16));
    assertThat(audio.bitrate()).isEqualTo(2_995_200L);
  }

  static Stream<Arguments> lossyTracksThatTheClientCannotCopy() {
    return Stream.of(
        Arguments.of("an AC-3 5.1 track", track("ac3", "5.1(side)", 6)),
        Arguments.of(
            "a DTS core 5.1 track that reports 24 bits",
            track("dts", "5.1(side)", 6)
                .audioProfile(Optional.of("DTS"))
                .bitDepth(OptionalInt.of(24))));
  }

  // The written bit depth (#503): a 16-bit lossless 7.1 track counts 48 kHz × 16 bits × 8
  // channels, 6,144 kb/s of PCM, at 3,993.6 kb/s.
  @Test
  @DisplayName("Should write and count FLAC at 16 bits when a lossless 7.1 track has 16 bits")
  void shouldWriteAndCountFlacAt16BitsWhenALossless71TrackHas16Bits() {
    createSession(
        sessionFor(track("pcm_s16le", "7.1", 8).bitDepth(OptionalInt.of(16)), flacIn71()));

    var audio = jobAudio();
    assertFlacEncode(audio, "7.1", 8);
    assertThat(audio.writtenSamples()).contains(new WrittenSamples(SAMPLE_RATE, 16));
    assertThat(audio.bitrate()).isEqualTo(3_993_600L);
  }

  @ParameterizedTest(name = "{0} without a probed depth writes {1} bits")
  @CsvSource({"pcm_s16le, 16, 3993600", "truehd, 24, 5990400"})
  @DisplayName("Should follow the source codec when the probe gives the track no bit depth")
  void shouldFollowTheSourceCodecWhenTheProbeGivesTheTrackNoBitDepth(
      String codec, int writtenDepth, long bitrate) {
    createSession(sessionFor(track(codec, "7.1", 8), flacIn71()));

    var audio = jobAudio();
    assertThat(audio.writtenSamples()).contains(new WrittenSamples(SAMPLE_RATE, writtenDepth));
    assertThat(audio.bitrate()).isEqualTo(bitrate);
  }

  // Hexagonal's back centre needs 6.1, beside its back pair as the side pair, and no FLAC layout
  // holds 7.1(wide)'s front-of-centre pair (ADR 0043, ADR 0105). Each 24-bit track counts 65 % of
  // 48 kHz × 24 bits × the FLAC layout's channels.
  @ParameterizedTest(name = "{0}")
  @MethodSource("losslessTracksInLayoutsThatFlacLacks")
  @DisplayName(
      "Should pad, rename or downmix into a FLAC layout when FLAC lacks the track's layout")
  void shouldPadRenameOrDownmixIntoAFlacLayoutWhenFlacLacksTheTracksLayout(
      FlacLayoutCase flacLayoutCase) {
    createSession(sessionFor(lossless24Bit(flacLayoutCase.track()), flacIn71()));

    var audio = jobAudio();
    assertFlacEncode(audio, flacLayoutCase.flacLayout(), flacLayoutCase.flacChannels());
    assertThat(audio.bitrate()).isEqualTo(flacLayoutCase.bitrate());
  }

  static Stream<FlacLayoutCase> losslessTracksInLayoutsThatFlacLacks() {
    return Stream.of(
        FlacLayoutCase.builder()
            .track(new TrackLayout("4.0", 4))
            .flacLayout("6.1")
            .flacChannels(7)
            .bitrate(5_241_600L)
            .build(),
        FlacLayoutCase.builder()
            .track(new TrackLayout("2.1", 3))
            .flacLayout("5.1(side)")
            .flacChannels(6)
            .bitrate(4_492_800L)
            .build(),
        FlacLayoutCase.builder()
            .track(new TrackLayout("7.0", 7))
            .flacLayout("7.1")
            .flacChannels(8)
            .bitrate(5_990_400L)
            .build(),
        FlacLayoutCase.builder()
            .track(new TrackLayout("6.1(back)", 7))
            .flacLayout("6.1")
            .flacChannels(7)
            .bitrate(5_241_600L)
            .build(),
        FlacLayoutCase.builder()
            .track(new TrackLayout("hexagonal", 6))
            .flacLayout("6.1")
            .flacChannels(7)
            .bitrate(5_241_600L)
            .build(),
        FlacLayoutCase.builder()
            .track(new TrackLayout("7.1(wide)", 8))
            .flacLayout("7.1")
            .flacChannels(8)
            .bitrate(5_990_400L)
            .build());
  }

  // ADR 0115: a FLAC entry of 6 or 7 takes a track of 7 or more channels in ADR 0105's downmix,
  // 5.1(side), or 5.0(side) for 7.0, which gains no low-frequency channel. Each 24-bit track counts
  // 65 % of 48 kHz × 24 bits × the written channels.
  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksOf7OrMoreChannelsUnderAFlacMaximumOf6Or7")
  @DisplayName(
      "Should downmix to FLAC 5.1 or 5.0 when a FLAC entry of 6 or 7 channels caps a track of 7 or"
          + " more")
  void shouldDownmixToFlac51Or50WhenAFlacEntryOf6Or7ChannelsCapsATrackOf7OrMore(
      CappedFlacCase cappedCase) {
    createSession(
        sessionFor(trueHd24Bit(cappedCase.track()), declaringFlacUpTo(cappedCase.flacMaximum())));

    var audio = jobAudio();
    assertFlacEncode(audio, cappedCase.flacLayout(), cappedCase.flacChannels());
    assertThat(audio.writtenSamples()).contains(new WrittenSamples(SAMPLE_RATE, 24));
    assertThat(audio.bitrate()).isEqualTo(cappedCase.bitrate());
  }

  static Stream<CappedFlacCase> tracksOf7OrMoreChannelsUnderAFlacMaximumOf6Or7() {
    return Stream.of(
        CappedFlacCase.builder()
            .track(new TrackLayout("7.1", 8))
            .flacMaximum(6)
            .flacLayout("5.1(side)")
            .flacChannels(6)
            .bitrate(4_492_800L)
            .build(),
        CappedFlacCase.builder()
            .track(new TrackLayout("7.1", 8))
            .flacMaximum(7)
            .flacLayout("5.1(side)")
            .flacChannels(6)
            .bitrate(4_492_800L)
            .build(),
        CappedFlacCase.builder()
            .track(new TrackLayout("7.0", 7))
            .flacMaximum(6)
            .flacLayout("5.0(side)")
            .flacChannels(5)
            .bitrate(3_744_000L)
            .build(),
        CappedFlacCase.builder()
            .track(new TrackLayout("7.0", 7))
            .flacMaximum(7)
            .flacLayout("5.0(side)")
            .flacChannels(5)
            .bitrate(3_744_000L)
            .build(),
        CappedFlacCase.builder()
            .track(new TrackLayout("6.1", 7))
            .flacMaximum(6)
            .flacLayout("5.1(side)")
            .flacChannels(6)
            .bitrate(4_492_800L)
            .build());
  }

  // ADR 0049: one entry must accept the whole output, so a track keeps FLAC 7.1 when one entry
  // accepts 8 channels and the frames, whichever comes first; ADR 0115 downmixes only when none
  // does, under an entry of 6 or 7 that accepts the frames itself.
  @ParameterizedTest(name = "{0}")
  @MethodSource("severalFlacEntries")
  @DisplayName(
      "Should encode FLAC in the most channels that one FLAC entry accepts when the client declares"
          + " several FLAC entries")
  void
      shouldEncodeFlacInTheMostChannelsThatOneFlacEntryAcceptsWhenTheClientDeclaresSeveralFlacEntries(
          SeveralFlacEntriesCase entriesCase) {
    createSession(
        sessionFor(
            trueHd24Bit(new TrackLayout("7.1", 8)), declaringFlac(entriesCase.flacEntries())));

    assertFlacEncode(jobAudio(), entriesCase.flacLayout(), entriesCase.flacChannels());
  }

  // A 48 kHz encode writes frames of 2,400 samples.
  static Stream<SeveralFlacEntriesCase> severalFlacEntries() {
    return Stream.of(
        SeveralFlacEntriesCase.builder()
            .scenario("FLAC entries of 6 and then 8 channels")
            .flacEntries(List.of(surround(AudioCodec.FLAC, 6), surround(AudioCodec.FLAC, 8)))
            .flacLayout("7.1")
            .flacChannels(8)
            .build(),
        SeveralFlacEntriesCase.builder()
            .scenario("a FLAC entry of 8 channels that refuses the frames, and one of 6")
            .flacEntries(
                List.of(
                    audioEntryBuilder(AudioCodec.FLAC)
                        .maxChannels(8)
                        .minBlockSize(OptionalInt.of(4_608))
                        .build(),
                    surround(AudioCodec.FLAC, 6)))
            .flacLayout("5.1(side)")
            .flacChannels(6)
            .build());
  }

  // ADR 0115 takes a FLAC downmix only of 7 or more channels under an entry of 6 or 7. Hexagonal
  // and 4.0 pad to 6.1, which an entry of 6 refuses. ADR 0105: an uncapped encode of 4.0 is
  // stereo, which only AAC keeps, and a 7.0 track that cannot keep its seven channels is in 5.0.
  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksThatTheFlacEntryCapsWithoutAFlacDownmix")
  @DisplayName(
      "Should take ADR 0050's encode when the FLAC entry caps a track of 6 or fewer channels or"
          + " accepts 5 or fewer")
  void shouldTakeAdr0050sEncodeWhenTheFlacEntryCapsATrackOf6OrFewerChannelsOrAccepts5OrFewer(
      LossyFallbackCase fallbackCase) {
    createSession(
        sessionFor(
            lossless24Bit(fallbackCase.track()), declaringFlacUpTo(fallbackCase.flacMaximum())));

    var audio = jobAudio();
    assertThat(audio.mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(audio.codec()).isEqualTo(fallbackCase.codec());
    assertThat(audio.channelLayout())
        .map(ChannelLayout::getFfmpegName)
        .contains(fallbackCase.layout());
    assertThat(audio.writtenSamples()).isEmpty();
  }

  static Stream<LossyFallbackCase> tracksThatTheFlacEntryCapsWithoutAFlacDownmix() {
    return Stream.of(
        LossyFallbackCase.builder()
            .track(new TrackLayout("hexagonal", 6))
            .flacMaximum(6)
            .codec("eac3")
            .layout("5.1(side)")
            .build(),
        LossyFallbackCase.builder()
            .track(new TrackLayout("4.0", 4))
            .flacMaximum(6)
            .codec("aac")
            .layout("stereo")
            .build(),
        LossyFallbackCase.builder()
            .track(new TrackLayout("7.1", 8))
            .flacMaximum(5)
            .codec("eac3")
            .layout("5.1(side)")
            .build(),
        LossyFallbackCase.builder()
            .track(new TrackLayout("7.0", 7))
            .flacMaximum(5)
            .codec("eac3")
            .layout("5.0(side)")
            .build());
  }

  // The server cannot count a FLAC encode without the rate that the encode keeps.
  @Test
  @DisplayName("Should take ADR 0050's encode when the probe knows no sample rate for the track")
  void shouldTakeAdr0050sEncodeWhenTheProbeKnowsNoSampleRateForTheTrack() {
    createSession(
        sessionFor(
            track("truehd", "7.1", 8).sampleRate(OptionalInt.empty()).bitDepth(OptionalInt.of(24)),
            flacIn71()));

    var audio = jobAudio();
    assertThat(audio.codec()).isEqualTo("eac3");
    assertThat(audio.channelLayout()).contains(ChannelLayout.FIVE_POINT_ONE_SIDE);
  }

  @Test
  @DisplayName("Should copy a FLAC track when a FLAC entry for HLS covers it")
  void shouldCopyAFlacTrackWhenAFlacEntryForHlsCoversIt() {
    createSession(sessionFor(track("flac", "7.1", 8).bitDepth(OptionalInt.of(24)), flacIn71()));

    var audio = jobAudio();
    assertThat(audio.mode()).isEqualTo(AudioMode.COPY);
    assertThat(audio.codec()).isEqualTo("flac");
  }

  // ADR 0050: the steps below a FLAC encode are the E-AC-3, AC-3 or AAC encode's. The copied video
  // counts the file's 5,000 kb/s, so beside the FLAC encode's 5,990.4 kb/s it exceeds 6,000 kb/s,
  // and beside E-AC-3 5.1 at 640 kb/s it fits.
  @Test
  @DisplayName(
      "Should step a FLAC encode down to E-AC-3 5.1 when a video copy beside it exceeds the maximum"
          + " bitrate")
  void shouldStepAFlacEncodeDownToEac351WhenAVideoCopyBesideItExceedsTheMaximumBitrate() {
    var session =
        createSession(
            sessionFor(track("truehd", "7.1", 8).bitDepth(OptionalInt.of(24)), flacIn71())
                .options(withMaximumBitrate(6_000_000)));

    var audio = jobAudio();
    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(audio)
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, 640_000L);
    assertThat(session.getTranscodeDecision().reasons())
        .contains(DecisionReason.AUDIO_LOWERED_FOR_BITRATE_LIMIT);
  }

  // The client declares only H.264, so the server encodes the HEVC video. Beside the FLAC encode's
  // 5,990.4 kb/s, no tier fits 3,000 kb/s; beside E-AC-3 5.1, the 360p tier's 800 kb/s does.
  @Test
  @DisplayName(
      "Should step a FLAC encode down to E-AC-3 5.1 when it leaves no encoded tier under the"
          + " maximum bitrate")
  void shouldStepAFlacEncodeDownToEac351WhenItLeavesNoEncodedTierUnderTheMaximumBitrate() {
    var session =
        createSession(
            sessionFor(track("truehd", "7.1", 8).bitDepth(OptionalInt.of(24)), flacIn71())
                .probe(defaultProbeBuilder().videoCodec("hevc"))
                .options(withMaximumBitrate(3_000_000)));

    var audio = jobAudio();
    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(audio)
        .extracting(AudioDecision::codec, AudioDecision::channels)
        .containsExactly("eac3", 6);
    assertThat(session.getTranscodeDecision().reasons())
        .contains(DecisionReason.AUDIO_LOWERED_FOR_BITRATE_LIMIT);
  }

  // #503: FFmpeg's MP4 muxer writes TrueHD in an mlpa entry and every DTS profile in an mp4a entry
  // of object type 0xA9, which the worker's init reader names mp4a.A9.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copyableTrueHdAndDtsTracks")
  @DisplayName(
      "Should copy a TrueHD or DTS track with its sample entry's codec string when an entry for HLS"
          + " of its codec covers it")
  void shouldCopyATrueHdOrDtsTrackWithItsSampleEntrysCodecStringWhenAnEntryForHlsOfItsCodecCoversIt(
      CopiedTrackCase copiedCase) {
    createSession(sessionFor(copiedCase.track(), declaringEac3And(copiedCase.entryCodec(), 8)));

    assertThat(jobAudio())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::hlsCodecString)
        .containsExactly(
            AudioMode.COPY, copiedCase.codec(), copiedCase.channels(), copiedCase.codecString());
  }

  static Stream<CopiedTrackCase> copyableTrueHdAndDtsTracks() {
    return Stream.of(
        CopiedTrackCase.builder()
            .scenario("a TrueHD 7.1 track")
            .track(trueHd24Bit(new TrackLayout("7.1", 8)))
            .entryCodec(AudioCodec.TRUEHD)
            .codec("truehd")
            .channels(8)
            .codecString("mlpa")
            .build(),
        copiedDts()
            .scenario("a DTS core 5.1 track")
            .track(dts("DTS", new TrackLayout("5.1(side)", 6)))
            .channels(6)
            .build(),
        copiedDts()
            .scenario("a DTS-HD MA 7.1 track")
            .track(dts("DTS-HD MA", new TrackLayout("7.1", 8)))
            .channels(8)
            .build(),
        copiedDts()
            .scenario("a DTS:X track")
            .track(dts("DTS-HD MA + DTS:X", new TrackLayout("7.1", 8)))
            .channels(8)
            .build());
  }

  // ADR 0043: the server never encodes TrueHD or DTS, so a track that its codec's entry does not
  // cover takes ADR 0050's encode.
  @ParameterizedTest(name = "{0}")
  @MethodSource("trueHdAndDts71Tracks")
  @DisplayName(
      "Should encode a TrueHD or DTS 7.1 track to E-AC-3 5.1 when its codec's entry accepts only 6"
          + " channels")
  void shouldEncodeATrueHdOrDts71TrackToEac351WhenItsCodecsEntryAcceptsOnly6Channels(
      String scenario, AudioCodec entryCodec, StreamInfo.StreamInfoBuilder track) {
    var session = createSession(sessionFor(track, declaringEac3And(entryCodec, 6)));

    assertThat(jobAudio())
        .extracting(AudioDecision::mode, AudioDecision::codec, AudioDecision::channels)
        .containsExactly(AudioMode.TRANSCODE, "eac3", 6);
    assertThat(session.getTranscodeDecision().reasons())
        .contains(DecisionReason.AUDIO_CHANNELS_NOT_DECLARED);
  }

  static Stream<Arguments> trueHdAndDts71Tracks() {
    var sevenOne = new TrackLayout("7.1", 8);
    return Stream.of(
        Arguments.of("a TrueHD 7.1 track", AudioCodec.TRUEHD, trueHd24Bit(sevenOne)),
        Arguments.of("a DTS-HD MA 7.1 track", AudioCodec.DTS, dts("DTS-HD MA", sevenOne)));
  }

  private StreamSession createSession(SessionRequest.SessionRequestBuilder requestBuilder) {
    var request = requestBuilder.build();
    var video = ProbeFixture.videoStreamBuilder(request.probe().build()).build();
    var source =
        request
            .probe()
            .streams(List.of(video, request.track().index(video.index() + 1).build()))
            .build();
    probeResults.setDefaultOutcome(ProbeFixture.completeProbe(source));
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
                .options(request.options().build())
                .capabilityDeclaration(request.declaration())
                .build()));
  }

  // A session that plays the track beside the file's H.264 video, at the automatic quality unless
  // the caller names other options.
  private static SessionRequest.SessionRequestBuilder sessionFor(
      StreamInfo.StreamInfoBuilder track, ClientCapabilityDeclaration declaration) {
    return SessionRequest.builder().track(track).declaration(declaration);
  }

  @Builder
  private record SessionRequest(
      @NonNull MediaProbe.MediaProbeBuilder probe,
      @NonNull StreamInfo.StreamInfoBuilder track,
      @NonNull ClientCapabilityDeclaration declaration,
      @NonNull StreamingOptions.StreamingOptionsBuilder options) {

    // Lombok builder defaults — its generated setters assign them
    @SuppressWarnings("java:S1068")
    private static class SessionRequestBuilder {
      private MediaProbe.MediaProbeBuilder probe = defaultProbeBuilder();
      private StreamingOptions.StreamingOptionsBuilder options =
          StreamingOptions.builder().quality(VideoQuality.AUTO);
    }
  }

  private AudioDecision jobAudio() {
    return transcodeExecutor.getStartedRequests().getFirst().transcodeDecision().audioDecision();
  }

  private static void assertFlacEncode(AudioDecision audio, String layout, int channels) {
    assertThat(audio.mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(audio.codec()).isEqualTo("flac");
    assertThat(audio.channelLayout()).map(ChannelLayout::getFfmpegName).contains(layout);
    assertThat(audio.channels()).isEqualTo(channels);
    assertThat(audio.hlsCodecString()).isEqualTo("fLaC");
  }

  private record TrackLayout(@NonNull String name, int channels) {}

  @Builder
  private record FlacLayoutCase(
      @NonNull TrackLayout track, @NonNull String flacLayout, int flacChannels, long bitrate) {

    @Override
    public String toString() {
      return track.name() + " as " + flacLayout;
    }
  }

  @Builder
  private record CappedFlacCase(
      @NonNull TrackLayout track,
      int flacMaximum,
      @NonNull String flacLayout,
      int flacChannels,
      long bitrate) {

    @Override
    public String toString() {
      return track.name() + " under a FLAC maximum of " + flacMaximum + " as " + flacLayout;
    }
  }

  @Builder
  private record SeveralFlacEntriesCase(
      @NonNull String scenario,
      @NonNull List<AudioCapabilityEntry> flacEntries,
      @NonNull String flacLayout,
      int flacChannels) {

    @Override
    public String toString() {
      return scenario;
    }
  }

  @Builder
  private record CopiedTrackCase(
      @NonNull String scenario,
      @NonNull StreamInfo.StreamInfoBuilder track,
      @NonNull AudioCodec entryCodec,
      @NonNull String codec,
      int channels,
      @NonNull String codecString) {

    @Override
    public String toString() {
      return scenario;
    }
  }

  @Builder
  private record LossyFallbackCase(
      @NonNull TrackLayout track, int flacMaximum, @NonNull String codec, @NonNull String layout) {

    @Override
    public String toString() {
      return track.name() + " under a FLAC maximum of " + flacMaximum;
    }
  }

  private static StreamInfo.StreamInfoBuilder lossless24Bit(TrackLayout layout) {
    return track("pcm_s24le", layout.name(), layout.channels()).bitDepth(OptionalInt.of(24));
  }

  private static StreamInfo.StreamInfoBuilder trueHd24Bit(TrackLayout layout) {
    return track("truehd", layout.name(), layout.channels()).bitDepth(OptionalInt.of(24));
  }

  private static StreamInfo.StreamInfoBuilder dts(String profile, TrackLayout layout) {
    return track("dts", layout.name(), layout.channels()).audioProfile(Optional.of(profile));
  }

  private static CopiedTrackCase.CopiedTrackCaseBuilder copiedDts() {
    return CopiedTrackCase.builder().entryCodec(AudioCodec.DTS).codec("dts").codecString("mp4a.A9");
  }

  // A 48 kHz audio track, its layout as probe version 7 stores it.
  private static StreamInfo.StreamInfoBuilder track(String codec, String layout, int channels) {
    return ProbeFixture.audioStreamBuilder(codec)
        .channels(OptionalInt.of(channels))
        .sampleRate(OptionalInt.of(SAMPLE_RATE))
        .audioProperties(
            Optional.of(
                AudioStreamProperties.builder().channelLayout(Optional.of(layout)).build()));
  }

  private static StreamingOptions.StreamingOptionsBuilder withMaximumBitrate(int maxBitrate) {
    return StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(maxBitrate);
  }

  private static ClientCapabilityDeclaration flacIn71() {
    return declaringFlacUpTo(8);
  }

  private static ClientCapabilityDeclaration declaringFlacUpTo(int flacMaximum) {
    return declaringFlac(List.of(surround(AudioCodec.FLAC, flacMaximum)));
  }

  // AAC, E-AC-3 5.1 and the FLAC entries, as a client that plays FLAC declares them.
  private static ClientCapabilityDeclaration declaringFlac(List<AudioCapabilityEntry> flacEntries) {
    return defaultDeclarationBuilder()
        .audio(
            Stream.concat(
                    Stream.of(
                        aacEntryBuilder().build(),
                        audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build()),
                    flacEntries.stream())
                .toList())
        .build();
  }

  // AAC, E-AC-3 5.1 and an entry of the codec.
  private static ClientCapabilityDeclaration declaringEac3And(AudioCodec codec, int maxChannels) {
    return defaultDeclarationBuilder()
        .audio(
            List.of(
                aacEntryBuilder().build(),
                surround(AudioCodec.EAC3, 6),
                surround(codec, maxChannels)))
        .build();
  }

  private static AudioCapabilityEntry surround(AudioCodec codec, int maxChannels) {
    return audioEntryBuilder(codec).maxChannels(maxChannels).build();
  }
}
