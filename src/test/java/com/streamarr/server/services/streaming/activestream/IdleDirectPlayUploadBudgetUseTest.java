package com.streamarr.server.services.streaming.activestream;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.AuditFieldSetter;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.fakes.FakeSessionProgressRepository;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A direct play is idle by the rule of every other stream session: no request and no timeline
 * report for longer than the session timeout. An idle one counts nothing (ADR 0104).
 */
@Tag("UnitTest")
@DisplayName("Idle Direct Play Upload Budget Use Tests")
class IdleDirectPlayUploadBudgetUseTest {

  private static final Duration LONGER_THAN_THE_SESSION_TIMEOUT = Duration.ofMinutes(2);
  private static final Duration SWEEP_INTERVAL = Duration.ofSeconds(15);
  private static final List<String> EVERY_VARIANT = List.of("480p", "1080p", "720p", "360p");

  @TempDir private Path mediaRoot;

  // Starts at the wall clock, which every request and report stamps as the last access.
  private final MutableClock clock = new MutableClock(new AtomicReference<>(Instant.now()));
  private final ServerSettingsService settings = defaultServerSettings();
  private final FakeSessionProgressRepository storedProgress = new FakeSessionProgressRepository();
  private final StreamingServerInstance server =
      new StreamingServerInstance(settings, clock, storedProgress);
  private final StreamingServerInstance elsewhere =
      new StreamingServerInstance(settings, clock, storedProgress);
  private Path source;

  @BeforeEach
  void setUp() throws IOException {
    source = Files.write(mediaRoot.resolve("movie.mkv"), new byte[] {1, 2, 3});
    // 80% of 10 Mb/s leaves 3 Mb/s beside a 5 Mb/s stream, room for 480p and 360p.
    setInternetUploadMegabitsPerSecond(10);
  }

  @Test
  @DisplayName(
      "Should count nothing and announce the playback session once when its direct play gets no"
          + " request and no report for the session timeout")
  void shouldCountNothingAndAnnounceOnceWhenADirectPlayGetsNoRequestAndNoReport() {
    var directPlay = playDirectPlay(server);
    leaveIdle(directPlay);

    server.reapSessions();
    server.reapSessions();

    assertThat(server.uploadBudgetUseOf(directPlay)).isEqualTo(UploadBudgetUse.SUSPENDED);
    assertThat(server.internetStreamsBitrate()).isZero();
    assertThat(server.activeInternetStreams()).isZero();
    assertThat(announcedBy(server)).containsExactly(directPlay.getPlaybackSessionId());
  }

  @Test
  @DisplayName("Should give another viewer's stream the freed share when a direct play is idle")
  void shouldGiveAnotherViewersStreamTheFreedShareWhenADirectPlayIsIdle() {
    var otherViewer = server.playEncode();
    var directPlay = playDirectPlay(server);
    assertThat(server.listedVariants(otherViewer)).containsExactly("480p", "360p");
    leaveIdle(directPlay);

    server.reapSessions();

    assertThat(server.listedVariants(otherViewer)).containsExactlyElementsOf(EVERY_VARIANT);
  }

  @Test
  @DisplayName(
      "Should count an idle direct play again and announce its playback session once when its"
          + " player requests the source")
  void shouldCountAnIdleDirectPlayAgainWhenItsPlayerRequestsTheSource() {
    var directPlay = playDirectPlay(server);
    suspendAsIdle(directPlay);

    server.requestSource(directPlay);
    server.requestSource(directPlay);

    assertThat(server.uploadBudgetUseOf(directPlay)).isEqualTo(UploadBudgetUse.COUNTED);
    assertThat(server.internetStreamsBitrate()).isEqualTo(5_000_000);
    assertThat(announcedBy(server)).containsExactly(directPlay.getPlaybackSessionId());
  }

  @Test
  @DisplayName(
      "Should count an idle direct play again and announce its playback session once when its"
          + " player reports that it plays")
  void shouldCountAnIdleDirectPlayAgainWhenItsPlayerReportsThatItPlays() {
    var directPlay = playDirectPlay(server);
    suspendAsIdle(directPlay);

    server.report(directPlay, PlaybackState.PLAYING);
    server.report(directPlay, PlaybackState.PLAYING);

    assertThat(server.uploadBudgetUseOf(directPlay)).isEqualTo(UploadBudgetUse.COUNTED);
    assertThat(server.internetStreamsBitrate()).isEqualTo(5_000_000);
    assertThat(announcedBy(server)).containsExactly(directPlay.getPlaybackSessionId());
  }

  @ParameterizedTest
  @EnumSource(value = PlaybackState.class, names = "PLAYING", mode = EnumSource.Mode.EXCLUDE)
  @DisplayName(
      "Should still count nothing for an idle direct play when its player reports that it does not"
          + " play")
  void shouldStillCountNothingWhenThePlayerOfAnIdleDirectPlayReportsThatItDoesNotPlay(
      PlaybackState state) {
    var directPlay = playDirectPlay(server);
    server.reportAt(directPlay, 30, PlaybackState.PLAYING);
    suspendAsIdle(directPlay);

    server.reportAt(directPlay, 40, state);

    assertThat(server.uploadBudgetUseOf(directPlay)).isEqualTo(UploadBudgetUse.SUSPENDED);
    assertThat(usesInLaterSweeps(directPlay, 8)).containsOnly(UploadBudgetUse.SUSPENDED);
    assertThat(announcedBy(server)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep counting a direct play that requested its source long ago when its player still"
          + " reports that it plays")
  void shouldKeepCountingADirectPlayWithoutANewRequestWhenItsPlayerStillReports() {
    var directPlay = playDirectPlay(server);
    server.report(directPlay, PlaybackState.PLAYING);
    leaveIdle(directPlay);
    // The stored progress does not change with the same position, so the report alone must count.
    server.report(directPlay, PlaybackState.PLAYING);

    server.reapSessions();

    assertThat(server.uploadBudgetUseOf(directPlay)).isEqualTo(UploadBudgetUse.COUNTED);
    assertThat(announcedBy(server)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should give a viewer at another server instance the freed share when a direct play is idle")
  void shouldGiveAViewerAtAnotherServerInstanceTheFreedShareWhenADirectPlayIsIdle() {
    var otherViewer = elsewhere.playEncode();
    var directPlay = playDirectPlay(server);
    elsewhere.receive(server.snapshot());
    assertThat(elsewhere.listedVariants(otherViewer)).containsExactly("480p", "360p");
    leaveIdle(directPlay);

    server.reapSessions();
    elsewhere.receive(server.snapshot());

    assertThat(elsewhere.listedVariants(otherViewer)).containsExactlyElementsOf(EVERY_VARIANT);
  }

  @Test
  @DisplayName(
      "Should count a moved playback session as another server instance plays it when the direct"
          + " play that it left here is idle")
  void shouldCountAMovedPlaybackSessionAsItPlaysElsewhereWhenTheDirectPlayItLeftHereIsIdle() {
    // 80% of 8 Mb/s leaves 1.4 Mb/s beside the direct play, and 4.8 Mb/s beside the 480p that the
    // playback session plays elsewhere. A playback session that counts nothing leaves room for all.
    setInternetUploadMegabitsPerSecond(8);
    var moved = UUID.randomUUID();
    var otherViewer = server.playEncode();
    var leftHere = playDirectPlay(server, moved);
    elsewhere.playEncode(startPlaybackBuilder().playbackSessionId(moved));
    server.receive(elsewhere.snapshot());
    assertThat(server.listedVariants(otherViewer)).containsExactly("360p");
    leaveIdle(leftHere);

    server.reapSessions();

    assertThat(server.listedVariants(otherViewer)).containsExactly("480p", "720p", "360p");
  }

  @Test
  @DisplayName(
      "Should count nothing here and announce nothing when a moved direct play plays on at another"
          + " server instance")
  void shouldCountNothingHereAndAnnounceNothingWhenAMovedDirectPlayPlaysOnElsewhere() {
    var leftHere = playDirectPlay(server);
    server.report(leftHere, PlaybackState.PLAYING);
    // It keeps its identifier there, so its reports change the stored progress of this one too.
    var playsElsewhere = elsewhere.startAgain(leftHere);
    server.receive(elsewhere.snapshot());
    leaveIdle(leftHere);
    elsewhere.reportAt(playsElsewhere, 40, PlaybackState.PLAYING);

    server.reapSessions();
    elsewhere.reportAt(playsElsewhere, 50, PlaybackState.PLAYING);
    server.reapSessions();
    elsewhere.reportAt(playsElsewhere, 60, PlaybackState.PLAYING);
    server.reapSessions();

    assertThat(elsewhere.internetStreamsBitrate()).isEqualTo(5_000_000);
    assertThat(server.uploadBudgetUseOf(leftHere)).isEqualTo(UploadBudgetUse.SUSPENDED);
    assertThat(announcedBy(server)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep counting a direct play that this server instance still sends when its player's"
          + " reports reach another one")
  void shouldKeepCountingADirectPlayWhenItsPlayersReportsReachAnotherServerInstance() {
    var directPlay = playDirectPlay(server);
    server.report(directPlay, PlaybackState.PLAYING);
    leaveIdle(directPlay);
    elsewhere.reportAt(directPlay, 40, PlaybackState.PLAYING);

    server.reapSessions();

    assertThat(server.uploadBudgetUseOf(directPlay)).isEqualTo(UploadBudgetUse.COUNTED);
    assertThat(server.internetStreamsBitrate()).isEqualTo(5_000_000);
    assertThat(announcedBy(server)).isEmpty();
  }

  // The gateway moves the reports first, then a stream request starts the playback session there.
  // After its end no snapshot carries it, and its last report changed the progress a moment ago.
  @Test
  @DisplayName(
      "Should still count nothing here and announce nothing when a moved direct play ended at"
          + " another server instance")
  void shouldStillCountNothingHereAndAnnounceNothingWhenAMovedDirectPlayEndedElsewhere() {
    var leftHere = playDirectPlay(server);
    server.report(leftHere, PlaybackState.PLAYING);
    leaveIdle(leftHere);
    elsewhere.reportAt(leftHere, 40, PlaybackState.PLAYING);
    server.reapSessions();
    var playsElsewhere = elsewhere.startAgain(leftHere);
    server.receive(elsewhere.snapshot());
    suspendAsIdle(leftHere);

    elsewhere.reportAt(playsElsewhere, 50, PlaybackState.PLAYING);
    elsewhere.close(playsElsewhere);
    server.receive(elsewhere.snapshot());

    assertThat(usesInLaterSweeps(leftHere, 8)).containsOnly(UploadBudgetUse.SUSPENDED);
    assertThat(announcedBy(server)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should count a suspended direct play again and announce its playback session once when its"
          + " player's reports reach another server instance")
  void shouldCountASuspendedDirectPlayAgainWhenItsPlayersReportsReachAnotherServerInstance() {
    var directPlay = playDirectPlay(server);
    server.report(directPlay, PlaybackState.PLAYING);
    suspendAsIdle(directPlay);
    elsewhere.reportAt(directPlay, 40, PlaybackState.PLAYING);

    server.reapSessions();

    assertThat(server.uploadBudgetUseOf(directPlay)).isEqualTo(UploadBudgetUse.COUNTED);
    assertThat(server.internetStreamsBitrate()).isEqualTo(5_000_000);
    assertThat(announcedBy(server)).containsExactly(directPlay.getPlaybackSessionId());
  }

  @Test
  @DisplayName(
      "Should suspend a direct play once more and leave it suspended when its player's reports at"
          + " another server instance stop")
  void shouldSuspendADirectPlayOnceMoreWhenItsPlayersReportsAtAnotherServerInstanceStop() {
    var directPlay = playDirectPlay(server);
    server.report(directPlay, PlaybackState.PLAYING);
    suspendAsIdle(directPlay);
    elsewhere.reportAt(directPlay, 40, PlaybackState.PLAYING);

    var uses = usesInLaterSweeps(directPlay, 8);

    // The report still counts in the sweep that runs the session timeout after it.
    assertThat(uses.subList(0, 5)).containsOnly(UploadBudgetUse.COUNTED);
    assertThat(uses.subList(5, 8)).containsOnly(UploadBudgetUse.SUSPENDED);
    assertThat(announcedBy(server)).hasSize(2);
  }

  @Test
  @DisplayName(
      "Should count nothing for an idle direct play when its player's report at another server"
          + " instance repeats the position")
  void shouldCountNothingWhenAReportAtAnotherServerInstanceRepeatsThePosition() {
    var directPlay = playDirectPlay(server);
    server.reportAt(directPlay, 30, PlaybackState.PLAYING);
    leaveIdle(directPlay);
    elsewhere.reportAt(directPlay, 30, PlaybackState.PAUSED);

    assertThat(usesInLaterSweeps(directPlay, 2)).containsOnly(UploadBudgetUse.SUSPENDED);
  }

  private void setInternetUploadMegabitsPerSecond(int megabitsPerSecond) {
    settings.changeUploadBudget(accountScopedBuilder().build(), Optional.of(megabitsPerSecond));
  }

  private StreamSession playDirectPlay(StreamingServerInstance instance) {
    return playDirectPlay(instance, UUID.randomUUID());
  }

  private StreamSession playDirectPlay(StreamingServerInstance instance, UUID playbackSessionId) {
    return instance.play5MegabitDirectPlay(
        startPlaybackBuilder().playbackSessionId(playbackSessionId), source);
  }

  private void leaveIdle(StreamSession session) {
    var lastHeardOf = clock.instant().minus(LONGER_THAN_THE_SESSION_TIMEOUT);
    session.setLastAccessedAt(lastHeardOf);
    storedProgress
        .findBySessionId(session.getStreamSessionId())
        .ifPresent(progress -> AuditFieldSetter.setLastModifiedOn(progress, lastHeardOf));
  }

  private void suspendAsIdle(StreamSession directPlay) {
    leaveIdle(directPlay);
    server.reapSessions();
    assertThat(server.uploadBudgetUseOf(directPlay)).isEqualTo(UploadBudgetUse.SUSPENDED);
    server.playbackChanges().clear();
  }

  // How the direct play counts after each of the next sweeps, which run every 15 seconds.
  private List<UploadBudgetUse> usesInLaterSweeps(StreamSession directPlay, int sweeps) {
    var uses = new ArrayList<UploadBudgetUse>();
    for (var sweep = 0; sweep < sweeps; sweep++) {
      server.reapSessions();
      uses.add(server.uploadBudgetUseOf(directPlay));
      clock.advance(SWEEP_INTERVAL);
    }

    return uses;
  }

  private static List<UUID> announcedBy(StreamingServerInstance instance) {
    return instance.playbackChanges().getEventsOfType(PlaybackSessionChangedEvent.class).stream()
        .map(PlaybackSessionChangedEvent::playbackSessionId)
        .toList();
  }
}
