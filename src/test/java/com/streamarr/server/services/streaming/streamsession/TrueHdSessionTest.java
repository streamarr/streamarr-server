package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SEVEN_ONE;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SURROUND;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.upTo;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.streaming.AudioCapabilityEntry;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.ReplacementAudioTrack;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.playbacksession.AudioTrackSwitchRejection;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.playbacksession.SwitchPlaybackAudioTrackCommand;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SessionRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("TrueHD Session Tests")
class TrueHdSessionTest {

  private static final Duration MEDIA_END = Duration.ofSeconds(7_200);
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final int TRUEHD_STREAM = 1;
  private static final int AC3_STREAM = 2;
  private static final int TRUEHD_POSITION = 0;
  private static final int AC3_POSITION = 1;
  private static final String AC3_TITLE = "Theatrical Mix";

  private final AudioSessionRig rig = new AudioSessionRig();
  private final AuthenticatedIdentity viewer =
      identityFor(defaultPlaybackAuthorityBuilder().build());
  private final PlaybackSessionService playback =
      PlaybackSessionService.builder()
          .eventPublisher(new CapturingEventPublisher())
          .streamingService(rig.streamingService())
          .authorityGate(new FakePlaybackAuthorityGate())
          .executor(Runnable::run)
          .maximumFormatAttempts(2)
          .clock(new MutableClock())
          .build();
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
      "Should encode the TrueHD track to FLAC 7.1 at 24 bits and the AC-3 track to FLAC 5.1 at 16"
          + " bits when a FLAC entry accepts 8 channels")
  void shouldEncodeTrueHdToFlac71At24BitsAndAc3ToFlac51At16BitsWhenAFlacEntryAccepts8Channels() {
    var session =
        rig.createSession(file(french()).declaration(declaring(upTo(AudioCodec.FLAC, 8))));

    assertThat(sessionCodec(session)).isEqualTo("flac");
    assertThat(defaultStream(session)).isEqualTo(TRUEHD_STREAM);
    assertThat(renditions(session))
        .containsExactly(
            tuple(TRUEHD_STREAM, AudioMode.TRANSCODE, "flac", 8, Optional.of(24)),
            tuple(AC3_STREAM, AudioMode.TRANSCODE, "flac", 6, Optional.of(16)));
    assertThat(encodedLayouts(session))
        .isEqualTo(Map.of(TRUEHD_STREAM, "7.1", AC3_STREAM, "5.1(side)"));
    assertThat(session.facts().replacementAudioTracks()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("ac3TracksBesideAFlacEntryOf6Channels")
  @DisplayName(
      "Should encode the TrueHD track to FLAC 5.1 at 24 bits as the default and the AC-3 track to"
          + " FLAC 5.1 at 16 bits when a FLAC entry accepts 6 channels")
  void shouldEncodeTrueHdToFlac51At24BitsAsTheDefaultWhenAFlacEntryAccepts6Channels(
      Declared declared) {
    var session = rig.createSession(declared.file());

    assertThat(sessionCodec(session)).isEqualTo("flac");
    assertThat(defaultStream(session)).isEqualTo(TRUEHD_STREAM);
    assertThat(renditions(session))
        .containsExactly(
            tuple(TRUEHD_STREAM, AudioMode.TRANSCODE, "flac", 6, Optional.of(24)),
            tuple(AC3_STREAM, AudioMode.TRANSCODE, "flac", 6, Optional.of(16)));
    assertThat(encodedLayouts(session))
        .isEqualTo(Map.of(TRUEHD_STREAM, "5.1(side)", AC3_STREAM, "5.1(side)"));
  }

  static Stream<Declared> ac3TracksBesideAFlacEntryOf6Channels() {
    return Stream.of(
        Declared.builder()
            .scenario("an AC-3 track in another language")
            .ac3Track(french())
            .entries(List.of(upTo(AudioCodec.FLAC, 6)))
            .build(),
        Declared.builder()
            .scenario("an AC-3 track in the same language that the declaration covers")
            .ac3Track(englishAc3())
            .entries(List.of(upTo(AudioCodec.FLAC, 6), upTo(AudioCodec.AC3, 6)))
            .build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("declarationsWithoutAFlacEntryOfMoreThan5Channels")
  @DisplayName(
      "Should encode the TrueHD track to the first of E-AC-3, AC-3 and AAC whose entry keeps more"
          + " than two of its channels when no FLAC entry accepts more than 5 channels")
  void shouldEncodeTrueHdToTheFirstOfEac3Ac3AndAacKeepingMoreThanTwoChannelsWhenNoFlacEntryTakes6(
      TrueHdEncode encode) {
    var session = rig.createSession(encode.file());

    assertThat(defaultStream(session)).isEqualTo(TRUEHD_STREAM);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::codec, AudioDecision::channels)
        .containsExactly(AudioMode.TRANSCODE, encode.codec(), encode.channels());
  }

  static Stream<TrueHdEncode> declarationsWithoutAFlacEntryOfMoreThan5Channels() {
    return Stream.of(
        TrueHdEncode.builder()
            .scenario("E-AC-3 and AC-3 entries")
            .entries(List.of(upTo(AudioCodec.EAC3, 6), upTo(AudioCodec.AC3, 6)))
            .codec("eac3")
            .channels(6)
            .build(),
        TrueHdEncode.builder()
            .scenario("a FLAC entry of 5 channels and an E-AC-3 entry")
            .entries(List.of(upTo(AudioCodec.FLAC, 5), upTo(AudioCodec.EAC3, 6)))
            .codec("eac3")
            .channels(6)
            .build(),
        TrueHdEncode.builder()
            .scenario("a stereo E-AC-3 entry and an AC-3 entry")
            .entries(List.of(upTo(AudioCodec.EAC3, 2), upTo(AudioCodec.AC3, 6)))
            .codec("ac3")
            .channels(6)
            .build(),
        TrueHdEncode.builder()
            .scenario("an AC-3 entry alone")
            .entries(List.of(upTo(AudioCodec.AC3, 6)))
            .codec("ac3")
            .channels(6)
            .build(),
        TrueHdEncode.builder()
            .scenario("an AAC entry of 6 channels")
            .entries(List.of(upTo(AudioCodec.AAC, 6)))
            .codec("aac")
            .channels(6)
            .build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("declarationsCoveringTheAc3TrackWithoutAFlacEntryOfMoreThan5Channels")
  @DisplayName(
      "Should copy the AC-3 track as the default when it shares the TrueHD track's language, the"
          + " declaration covers it, and no FLAC entry accepts more than 5 channels")
  void shouldCopyTheAc3TrackAsTheDefaultWhenItSharesTheLanguageWithoutAFlacEntryOfMoreThan5(
      Declared declared) {
    var session = rig.createSession(declared.file());

    assertThat(defaultStream(session)).isEqualTo(AC3_STREAM);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::codec, AudioDecision::channels)
        .containsExactly(AudioMode.COPY, "ac3", 6);
  }

  static Stream<Declared> declarationsCoveringTheAc3TrackWithoutAFlacEntryOfMoreThan5Channels() {
    return Stream.of(
        Declared.builder()
            .scenario("an AC-3 entry alone")
            .ac3Track(englishAc3())
            .entries(List.of(upTo(AudioCodec.AC3, 6)))
            .build(),
        Declared.builder()
            .scenario("E-AC-3 and AC-3 entries")
            .ac3Track(englishAc3())
            .entries(List.of(upTo(AudioCodec.EAC3, 6), upTo(AudioCodec.AC3, 6)))
            .build(),
        Declared.builder()
            .scenario("a FLAC entry of 5 channels and an AC-3 entry")
            .ac3Track(englishAc3())
            .entries(List.of(upTo(AudioCodec.FLAC, 5), upTo(AudioCodec.AC3, 6)))
            .build());
  }

  @Test
  @DisplayName(
      "Should copy the TrueHD track and list the AC-3 track for a replacement when the declaration"
          + " has a TrueHD entry")
  void
      shouldCopyTheTrueHdTrackAndListTheAc3TrackForAReplacementWhenTheDeclarationHasATrueHdEntry() {
    var copy = rig.createSession(file(englishAc3()).declaration(declaringTrueHd()));

    assertThat(sessionCodec(copy)).isEqualTo("truehd");
    assertThat(defaultStream(copy)).isEqualTo(TRUEHD_STREAM);
    assertThat(renditions(copy))
        .containsExactly(tuple(TRUEHD_STREAM, AudioMode.COPY, "truehd", 8, Optional.empty()));
    assertThat(copy.facts().replacementAudioTracks())
        .containsExactly(
            ReplacementAudioTrack.builder()
                .position(AC3_POSITION)
                .name(AC3_TITLE)
                .languageTag(Optional.of("en"))
                .mediaEnd(MEDIA_END)
                .build());
  }

  @Test
  @DisplayName(
      "Should copy the AC-3 track as the default and encode the TrueHD track to AC-3 at the"
          + " viewer's position when the viewer switches to the AC-3 track")
  void shouldCopyTheAc3TrackAndEncodeTheTrueHdTrackToAc3WhenTheViewerSwitchesToTheAc3Track() {
    var started = start(file(englishAc3()).declaration(declaringTrueHd()));

    var switched = accepted(playback.switchAudioTrack(switchingTo(started, AC3_POSITION)));

    var replacement = readySession(switched);
    assertThat(replacement.getStartPosition()).contains(VIEWER_POSITION);
    assertThat(sessionCodec(replacement)).isEqualTo("ac3");
    assertThat(defaultStream(replacement)).isEqualTo(AC3_STREAM);
    assertThat(renditions(replacement))
        .containsExactly(
            tuple(TRUEHD_STREAM, AudioMode.TRANSCODE, "ac3", 6, Optional.empty()),
            tuple(AC3_STREAM, AudioMode.COPY, "ac3", 6, Optional.empty()));
    assertThat(switched.formatAttemptCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should list the TrueHD track for a replacement back to its copy when the viewer switched to"
          + " the AC-3 track")
  void shouldListTheTrueHdTrackForAReplacementBackToItsCopyWhenTheViewerSwitchedToTheAc3Track() {
    var started = start(file(englishAc3()).declaration(declaringTrueHd()));

    var switched = accepted(playback.switchAudioTrack(switchingTo(started, AC3_POSITION)));

    assertThat(readySession(switched).facts().replacementAudioTracks())
        .containsExactly(
            ReplacementAudioTrack.builder()
                .position(TRUEHD_POSITION)
                .name("English · TrueHD 7.1 2")
                .languageTag(Optional.of("en"))
                .mediaEnd(MEDIA_END)
                .build());
  }

  // ADR 0114 builds both of the TrueHD track's entries from its source format, so the replacement,
  // which comes after the rendition, takes the number.
  @Test
  @DisplayName(
      "Should name the TrueHD track's AC-3 rendition apart from its replacement when the viewer"
          + " switched to the AC-3 track")
  void shouldNameTheTrueHdTracksAc3RenditionApartFromItsReplacementWhenTheViewerSwitchedToAc3() {
    var started = start(file(englishAc3()).declaration(declaringTrueHd()));

    var switched = accepted(playback.switchAudioTrack(switchingTo(started, AC3_POSITION)));

    var playlist = playlists.generateMultivariantPlaylist(readySession(switched), "t");
    assertThat(playlist)
        .contains(",NAME=\"English · TrueHD 7.1\",")
        .contains(",NAME=\"" + AC3_TITLE + "\",")
        .doesNotContain("TrueHD 7.1 2");
  }

  @Test
  @DisplayName(
      "Should start no job when the viewer chooses the encoded rendition of a copyable TrueHD track")
  void shouldStartNoJobWhenTheViewerChoosesTheEncodedRenditionOfACopyableTrueHdTrack() {
    var started = start(file(englishAc3()).declaration(declaringTrueHd()));
    var ac3 = accepted(playback.switchAudioTrack(switchingTo(started, AC3_POSITION)));
    var playing = readySession(ac3);
    var jobs = rig.transcodeExecutor().getStartedRequests().size();
    var name = "English · TrueHD 7.1";
    assertThat(playlists.generateMultivariantPlaylist(playing, "t"))
        .contains(",NAME=\"" + name + "\",");
    assertThat(playing.facts().replacementAudioTracks())
        .extracting(ReplacementAudioTrack::position)
        .containsExactly(TRUEHD_POSITION);

    var switched =
        accepted(playback.switchAudioTrack(switchingFrom(ac3).audioRenditionName(name).build()));

    assertThat(streamIdOf(switched)).isEqualTo(streamIdOf(ac3));
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(jobs);
  }

  @Test
  @DisplayName("Should refuse the replacement name when the same track also has a rendition")
  void shouldRefuseTheReplacementNameWhenTheSameTrackAlsoHasARendition() {
    var started = start(file(englishAc3()).declaration(declaringTrueHd()));
    var ac3 = accepted(playback.switchAudioTrack(switchingTo(started, AC3_POSITION)));
    var replacement = readySession(ac3).facts().replacementAudioTracks().getFirst();

    var outcome =
        playback.switchAudioTrack(
            switchingFrom(ac3).audioRenditionName(replacement.name()).build());

    assertThat(rejectionOf(outcome))
        .isEqualTo(new AudioTrackSwitchRejection.AudioRenditionNotFound());
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(ac3));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copyableTracksThatAnAc3SessionEncodes")
  @DisplayName(
      "Should list a TrueHD or DTS track for a replacement when the session encodes it and its own"
          + " session would copy it")
  void shouldListATrueHdOrDtsTrackForAReplacementWhenTheSessionEncodesItAndItsOwnSessionCopiesIt(
      CopyableTrack copyable) {
    var session =
        rig.createSession(
            sessionWith(
                    copyable.track().isDefault(true).endTime(Optional.of(MEDIA_END)),
                    englishAc3().endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(MEDIA_END))
                .probe(defaultProbeBuilder().duration(MEDIA_END))
                .audioTrackPosition(OptionalInt.of(AC3_POSITION))
                .declaration(declaring(upTo(copyable.entry(), 8), upTo(AudioCodec.AC3, 6))));

    assertThat(delivery(session).renditions())
        .extracting(
            AudioRendition::streamIndex,
            rendition -> rendition.decision().mode(),
            rendition -> rendition.decision().codec())
        .containsExactly(
            tuple(TRUEHD_STREAM, AudioMode.TRANSCODE, "ac3"),
            tuple(AC3_STREAM, AudioMode.COPY, "ac3"));
    assertThat(session.facts().replacementAudioTracks())
        .extracting(ReplacementAudioTrack::position)
        .containsExactly(TRUEHD_POSITION);
  }

  static Stream<CopyableTrack> copyableTracksThatAnAc3SessionEncodes() {
    return Stream.of(
        CopyableTrack.builder()
            .scenario("a TrueHD 7.1 track")
            .track(english("truehd", SEVEN_ONE).bitDepth(OptionalInt.of(24)))
            .entry(AudioCodec.TRUEHD)
            .build(),
        CopyableTrack.builder()
            .scenario("a DTS-HD MA 7.1 track")
            .track(
                english("dts", SEVEN_ONE)
                    .audioProfile(Optional.of("DTS-HD MA"))
                    .bitDepth(OptionalInt.of(24)))
            .entry(AudioCodec.DTS)
            .build());
  }

  @Test
  @DisplayName(
      "Should list no replacement for a second TrueHD track when the TrueHD session copies it")
  void shouldListNoReplacementForASecondTrueHdTrackWhenTheTrueHdSessionCopiesIt() {
    var session =
        rig.createSession(
            file(english("truehd", SEVEN_ONE).language(Optional.of("fre")))
                .declaration(declaringTrueHd()));

    assertThat(renditions(session))
        .containsExactly(
            tuple(TRUEHD_STREAM, AudioMode.COPY, "truehd", 8, Optional.empty()),
            tuple(AC3_STREAM, AudioMode.COPY, "truehd", 8, Optional.empty()));
    assertThat(session.facts().replacementAudioTracks()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should list no replacement for the TrueHD track when the session encodes it because no"
          + " entry covers its copy")
  void shouldListNoReplacementForTheTrueHdTrackWhenNoEntryCoversItsCopy() {
    var session =
        rig.createSession(
            file(englishAc3())
                .audioTrackPosition(OptionalInt.of(AC3_POSITION))
                .declaration(declaring(upTo(AudioCodec.FLAC, 8), upTo(AudioCodec.AC3, 6))));

    assertThat(renditions(session))
        .containsExactly(
            tuple(TRUEHD_STREAM, AudioMode.TRANSCODE, "ac3", 6, Optional.empty()),
            tuple(AC3_STREAM, AudioMode.COPY, "ac3", 6, Optional.empty()));
    assertThat(session.facts().replacementAudioTracks()).isEmpty();
  }

  // ADR 0043 lists a track whose copy a capability entry accepts, whatever the viewer's limits.
  @Test
  @DisplayName(
      "Should list the TrueHD track for a replacement when the viewer's maximum bitrate would step"
          + " its copy down in its own stream session")
  void shouldListTheTrueHdTrackForAReplacementWhenTheMaximumBitrateWouldStepItsCopyDown() {
    var session = rig.createSession(trueHdOverTheMaximumBesideAc3());

    assertThat(defaultStream(session)).isEqualTo(AC3_STREAM);
    assertThat(session.facts().replacementAudioTracks())
        .extracting(ReplacementAudioTrack::position)
        .containsExactly(TRUEHD_POSITION);
  }

  // The replacement stream session takes the step of the viewer's maximum bitrate (ADR 0050).
  @Test
  @DisplayName(
      "Should play the TrueHD track as an E-AC-3 encode in its replacement when the viewer's maximum"
          + " bitrate steps its copy down")
  void
      shouldPlayTheTrueHdTrackAsAnEac3EncodeInItsReplacementWhenTheMaximumBitrateStepsItsCopyDown() {
    var started = start(trueHdOverTheMaximumBesideAc3());

    var replaced = accepted(playback.switchAudioTrack(switchingTo(started, TRUEHD_POSITION)));

    var replacement = readySession(replaced);
    assertThat(streamIdOf(replaced)).isNotEqualTo(streamIdOf(started));
    assertThat(defaultStream(replacement)).isEqualTo(TRUEHD_STREAM);
    assertThat(replacement.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::codec)
        .containsExactly(AudioMode.TRANSCODE, "eac3");
    assertThat(replaced.formatAttemptCount()).isEqualTo(1);
  }

  // A stream that an earlier format attempt copied without samples ends early (ADR 0094), so the
  // server encodes it whatever entry accepts its copy.
  @Test
  @DisplayName(
      "Should list no replacement for a TrueHD track when an earlier format attempt found it ending"
          + " early")
  void shouldListNoReplacementForATrueHdTrackWhenAnEarlierFormatAttemptFoundItEndingEarly() {
    var session =
        rig.createSession(
            file(englishAc3())
                .audioTrackPosition(OptionalInt.of(AC3_POSITION))
                .streamsEndingEarly(Set.of(TRUEHD_STREAM))
                .declaration(declaring(upTo(AudioCodec.TRUEHD, 8), upTo(AudioCodec.AC3, 6))));

    assertThat(defaultStream(session)).isEqualTo(AC3_STREAM);
    assertThat(session.facts().replacementAudioTracks()).isEmpty();
  }

  // Beside the video copy's 5,000 kb/s, the TrueHD copy's 4,000 kb/s exceeds the 6,000 kb/s
  // maximum, so the session steps the default track down to an encode.
  @Test
  @DisplayName(
      "Should list no replacement for the TrueHD default track when the viewer's maximum bitrate"
          + " steps its copy down to an encode")
  void shouldListNoReplacementForTheTrueHdDefaultTrackWhenTheMaximumBitrateStepsItsCopyDown() {
    var session =
        rig.createSession(
            sessionWith(
                    english("truehd", SEVEN_ONE)
                        .isDefault(true)
                        .bitDepth(OptionalInt.of(24))
                        .bitrate(OptionalLong.of(4_000_000))
                        .endTime(Optional.of(MEDIA_END)),
                    french().endTime(Optional.of(MEDIA_END)))
                .videoEnd(Optional.of(MEDIA_END))
                .videoBitrate(OptionalLong.of(5_000_000))
                .probe(defaultProbeBuilder().duration(MEDIA_END))
                .options(
                    StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(6_000_000))
                .declaration(declaring(upTo(AudioCodec.TRUEHD, 8), upTo(AudioCodec.EAC3, 6))));

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::codec)
        .containsExactly(AudioMode.TRANSCODE, "eac3");
    assertThat(session.facts().replacementAudioTracks()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should copy the TrueHD track again without spending a format attempt when the viewer"
          + " switches back to it")
  void shouldCopyTheTrueHdTrackAgainWithoutSpendingAFormatAttemptWhenTheViewerSwitchesBackToIt() {
    var started = start(file(englishAc3()).declaration(declaringTrueHd()));
    var ac3 = accepted(playback.switchAudioTrack(switchingTo(started, AC3_POSITION)));

    var back = accepted(playback.switchAudioTrack(switchingTo(ac3, TRUEHD_POSITION)));

    var copy = readySession(back);
    assertThat(streamIdOf(back)).isNotEqualTo(streamIdOf(ac3));
    assertThat(sessionCodec(copy)).isEqualTo("truehd");
    assertThat(defaultStream(copy)).isEqualTo(TRUEHD_STREAM);
    assertThat(back.formatAttemptCount()).isEqualTo(1);
  }

  private PlaybackSessionSnapshot start(SessionRequest.SessionRequestBuilder file) {
    var request = file.build();
    return accepted(
        playback.start(
            StartPlaybackSessionCommand.builder()
                .networkRoute(NetworkRoute.INTERNET)
                .playbackSessionId(UUID.randomUUID())
                .mediaFileId(rig.storeFile(request))
                .identity(viewer)
                .options(request.options().build())
                .capabilityDeclaration(request.declaration())
                .build()));
  }

  private SwitchPlaybackAudioTrackCommand switchingTo(
      PlaybackSessionSnapshot snapshot, int trackPosition) {
    return switchingFrom(snapshot).audioTrackPosition(trackPosition).build();
  }

  private SwitchPlaybackAudioTrackCommand.SwitchPlaybackAudioTrackCommandBuilder switchingFrom(
      PlaybackSessionSnapshot snapshot) {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(snapshot.playbackSessionId())
        .streamSessionId(streamIdOf(snapshot))
        .identity(viewer)
        .position(VIEWER_POSITION);
  }

  private static UUID streamIdOf(PlaybackSessionSnapshot snapshot) {
    return snapshot.currentFormatAttempt().streamSessionId();
  }

  private static StreamSession readySession(PlaybackSessionSnapshot snapshot) {
    assertThat(snapshot.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    return ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
  }

  private static SessionRequest.SessionRequestBuilder file(StreamInfo.StreamInfoBuilder ac3Track) {
    return sessionWith(
            english("truehd", SEVEN_ONE)
                .isDefault(true)
                .bitDepth(OptionalInt.of(24))
                .endTime(Optional.of(MEDIA_END)),
            ac3Track.endTime(Optional.of(MEDIA_END)))
        .videoEnd(Optional.of(MEDIA_END))
        .probe(defaultProbeBuilder().duration(MEDIA_END));
  }

  // Beside a 5,000 kb/s video copy, the 4,000 kb/s TrueHD copy exceeds the 6,000 kb/s maximum, so a
  // stream session with the TrueHD track as its default track steps it down to an encode.
  private static SessionRequest.SessionRequestBuilder trueHdOverTheMaximumBesideAc3() {
    return sessionWith(
            english("truehd", SEVEN_ONE)
                .isDefault(true)
                .bitDepth(OptionalInt.of(24))
                .bitrate(OptionalLong.of(4_000_000))
                .endTime(Optional.of(MEDIA_END)),
            englishAc3().bitrate(OptionalLong.of(640_000)).endTime(Optional.of(MEDIA_END)))
        .videoEnd(Optional.of(MEDIA_END))
        .videoBitrate(OptionalLong.of(5_000_000))
        .probe(defaultProbeBuilder().duration(MEDIA_END))
        .options(StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(6_000_000))
        .declaration(
            declaring(
                upTo(AudioCodec.TRUEHD, 8), upTo(AudioCodec.AC3, 6), upTo(AudioCodec.EAC3, 6)));
  }

  private static StreamInfo.StreamInfoBuilder french() {
    return english("ac3", SURROUND).language(Optional.of("fre"));
  }

  private static StreamInfo.StreamInfoBuilder englishAc3() {
    return english("ac3", SURROUND).title(Optional.of(AC3_TITLE));
  }

  private static ClientCapabilityDeclaration declaringTrueHd() {
    return declaring(upTo(AudioCodec.FLAC, 8), upTo(AudioCodec.TRUEHD, 8), upTo(AudioCodec.AC3, 6));
  }

  private static String sessionCodec(StreamSession session) {
    return session.getTranscodeDecision().audioDecision().codec();
  }

  private static int defaultStream(StreamSession session) {
    return delivery(session).defaultTrackStreamIndex();
  }

  private static List<Tuple> renditions(StreamSession session) {
    return delivery(session).renditions().stream().map(TrueHdSessionTest::described).toList();
  }

  private static Map<Integer, String> encodedLayouts(StreamSession session) {
    return delivery(session).renditions().stream()
        .filter(rendition -> rendition.decision().channelLayout().isPresent())
        .collect(
            Collectors.toMap(
                AudioRendition::streamIndex,
                rendition -> rendition.decision().channelLayout().orElseThrow().getFfmpegName()));
  }

  private static Tuple described(AudioRendition rendition) {
    var decision = rendition.decision();
    return tuple(
        rendition.streamIndex(),
        decision.mode(),
        decision.codec(),
        decision.channels(),
        decision.writtenSamples().map(WrittenSamples::bitDepth));
  }

  private static SessionAudioDelivery.Renditions delivery(StreamSession session) {
    var delivery = session.getTranscodeDecision().audioDelivery();
    assertThat(delivery).isInstanceOf(SessionAudioDelivery.Renditions.class);
    return (SessionAudioDelivery.Renditions) delivery;
  }

  // The TrueHD default track beside the case's AC-3 track, under the case's entries.
  @Builder
  private record Declared(
      @NonNull String scenario,
      @NonNull StreamInfo.StreamInfoBuilder ac3Track,
      @NonNull List<AudioCapabilityEntry> entries) {

    SessionRequest.SessionRequestBuilder file() {
      return TrueHdSessionTest.file(ac3Track)
          .declaration(declaring(entries.toArray(AudioCapabilityEntry[]::new)));
    }

    @Override
    public String toString() {
      return scenario;
    }
  }

  // The TrueHD default track beside an AC-3 track in French, and the encode that it takes.
  @Builder
  private record TrueHdEncode(
      @NonNull String scenario,
      @NonNull List<AudioCapabilityEntry> entries,
      @NonNull String codec,
      int channels) {

    SessionRequest.SessionRequestBuilder file() {
      return TrueHdSessionTest.file(french())
          .declaration(declaring(entries.toArray(AudioCapabilityEntry[]::new)));
    }

    @Override
    public String toString() {
      return scenario;
    }
  }

  @Builder
  private record CopyableTrack(
      @NonNull String scenario,
      @NonNull StreamInfo.StreamInfoBuilder track,
      @NonNull AudioCodec entry) {

    @Override
    public String toString() {
      return scenario;
    }
  }
}
