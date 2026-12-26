package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.clientThatPlaysEveryRange;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.encoder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.hevc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.sessionOf;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.withAnImageTrack;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.StreamRequestUrl;
import com.streamarr.server.services.streaming.signed.SignedDecisions;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification;
import com.streamarr.server.services.streaming.signed.StreamSessionRestarts;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A playback session of one server instance that another one starts again from the stream URL, as
 * in a rolling update (ADR 0119).
 */
@Tag("UnitTest")
@DisplayName("Playback Session On Another Server Instance Tests")
class PlaybackSessionOnAnotherServerInstanceTest {

  private static final int SOURCE_BYTES = 1000;

  private final LowerVariantPlayback first = new LowerVariantPlayback();
  private final LowerVariantPlayback second = new LowerVariantPlayback();
  private final StreamSessionRestarts restartsOnTheSecond =
      second.restarts(LowerVariantPlayback.signedDecisions());
  private final StartPlaybackSessionCommand auto = first.startAuto(clientThatPlaysEveryRange());

  @TempDir private Path directory;

  // The second instance knows no upload speed, so it can name only one that the first one signed.
  @BeforeEach
  void leaveNoRoomForACopyOnTheFirstInstance() {
    first.startAPlaybackThatLeavesNoRoomForTheNextCopy();
    var h264 = encoder("h264", "libx264", Set.of(VideoEncodeFeature.BURN_IN_PGS));
    Stream.of(first, second)
        .forEach(server ->
            server.getWorkers().setTargetEncoders(ExecutionTargetId.LOCAL, List.of(h264)));
  }

  @Test
  @DisplayName(
      "Should keep HDR_NOT_KEPT and the upload speed that caused it when another server instance"
          + " starts the playback session again")
  void shouldKeepHdrNotKeptAndTheUploadSpeedWhenAnotherInstanceStartsThePlaybackSessionAgain()
      throws IOException {
    storeTheSource(hevc(CompatibleBase.PQ));
    var playing = accepted(first.getPlayback().start(auto));
    assertThat(playing.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);

    var moved = startOnTheSecondInstance(playing, auto);

    assertThat(sessionOf(moved).getVideoRange()).isEqualTo(VideoRange.SDR);
    assertThat(moved.requestedChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(moved.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(moved.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(moved.formatChangeCause()).contains(new UploadBudgetCause(11));
  }

  @Test
  @DisplayName(
      "Should keep Original as the requested choice and COPY_FAILED when another server instance"
          + " starts the encode after a failed copy again")
  void shouldKeepOriginalAndCopyFailedWhenAnotherInstanceStartsTheEncodeAfterAFailedCopyAgain()
      throws IOException {
    storeTheSource(hevc(CompatibleBase.PQ));
    var original = choosing(VideoQuality.ORIGINAL);
    var copy = accepted(first.getPlayback().start(original));
    assertThatItCopies(copy);
    var encode = first.rejectCurrentFormatAttempt(copy, original);

    var moved = startOnTheSecondInstance(encode, original);

    assertThat(moved.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(moved.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(moved.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(moved.formatChangeCause()).isEmpty();
  }

  // Original that reached an encode stays in Auto, also when a later stream session copies.
  @Test
  @DisplayName(
      "Should play Auto when another server instance starts a copy again that plays in Auto after"
          + " Original burned in a subtitle")
  void shouldPlayAutoWhenAnotherInstanceStartsACopyAgainThatPlaysInAutoAfterOriginal()
      throws IOException {
    first.setInternetUploadMegabitsPerSecond(500);
    storeTheSource(withAnImageTrack(sdrH264()));
    var original = choosing(VideoQuality.ORIGINAL);
    var started = accepted(first.getPlayback().start(original));
    var burnedIn = first.switchSubtitle(started, original, OptionalInt.of(0));
    assertThat(sessionOf(burnedIn).getTranscodeDecision().burnedInSubtitle()).isPresent();
    var off = first.switchSubtitle(burnedIn, original, OptionalInt.empty());
    assertThatItCopies(off);

    var moved = startOnTheSecondInstance(off, original);

    assertThat(moved.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(moved.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(moved.formatChange()).contains(PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED);
  }

  @Test
  @DisplayName(
      "Should name no format change when HDR played again before another server instance starts the"
          + " playback session again")
  void shouldNameNoFormatChangeWhenHdrPlayedAgainBeforeAnotherInstanceStartsItAgain()
      throws IOException {
    storeTheSource(hevc(CompatibleBase.PQ));
    var sdr = accepted(first.getPlayback().start(auto));
    var signedInSdr = signedDecisionsIn(streamUrlOf(sdr));
    assertThat(signedInSdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(signedInSdr.formatChangeUploadMegabitsPerSecond()).hasValue(11);
    var hdr = first.rejectCurrentFormatAttempt(sdr, auto);

    var moved = startOnTheSecondInstance(hdr, auto);

    assertThat(sessionOf(moved).getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(moved.requestedChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(moved.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(moved.formatChange()).isEmpty();
    assertThat(moved.formatChangeCause()).isEmpty();
  }

  // A playback session that started again starts no other stream session, so its player starts a
  // new playback session on the server's closed answer.
  @Test
  @DisplayName(
      "Should name no format change when the player starts a new playback session in HDR after"
          + " another server instance started the earlier one again")
  void shouldNameNoFormatChangeWhenThePlayerStartsANewPlaybackSessionInHdrAfterTheMove()
      throws IOException {
    storeTheSource(hevc(CompatibleBase.PQ));
    var moved = startOnTheSecondInstance(accepted(first.getPlayback().start(auto)), auto);
    assertThat(moved.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);

    var next = accepted(second.getPlayback().start(choosing(VideoQuality.AUTO)));

    assertThat(sessionOf(next).getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(next.formatChange()).isEmpty();
    assertThat(next.formatChangeCause()).isEmpty();
  }

  private PlaybackSessionSnapshot startOnTheSecondInstance(
      PlaybackSessionSnapshot playing, StartPlaybackSessionCommand viewer) {
    var url = streamUrlOf(playing);
    var holdsIt =
        restartsOnTheSecond.ensureStreamSessionPresent(
            url.streamSessionId(), () -> url, playbackIdentityOf(viewer, url));
    assertThat(holdsIt).isTrue();
    return second.snapshotOf(playing, viewer);
  }

  // The stream URL that the client reads from the first instance's snapshot.
  private static StreamRequestUrl streamUrlOf(PlaybackSessionSnapshot playing) {
    var details =
        PlaybackSessionDetails.of(
            playing,
            LowerVariantPlayback.signedDecisions()::signedDecisionsOf,
            _ -> UploadBudgetUse.COUNTED);
    if (details.currentFormatAttempt()
        instanceof PlaybackSessionDetails.FormatAttempt.Ready(var streamSession)) {
      return new StreamRequestUrl(
          streamSession.id(),
          streamSession.signedDecisions(),
          Optional.of(details.id().toString()));
    }

    throw new AssertionError("Expected a ready format attempt: " + playing.currentFormatAttempt());
  }

  private SignedDecisions signedDecisionsIn(StreamRequestUrl url) {
    var verification =
        LowerVariantPlayback.signedDecisions().verify(url, playbackIdentityOf(auto, url));
    if (verification instanceof SignedDecisionsVerification.Verified(var decisions)) {
      return decisions;
    }

    throw new AssertionError("Expected signed decisions that verify: " + verification);
  }

  private static void assertThatItCopies(PlaybackSessionSnapshot playing) {
    var session = sessionOf(playing);
    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
  }

  private static AuthenticatedIdentity playbackIdentityOf(
      StartPlaybackSessionCommand viewer, StreamRequestUrl url) {
    var identity = viewer.identity();
    return AuthenticatedIdentityFixture.defaultIdentityBuilder()
        .accountId(identity.accountId())
        .authSessionId(identity.authSessionId())
        .householdId(identity.householdId())
        .contextHouseholdId(identity.contextHouseholdId())
        .profileId(identity.profileId())
        .streamSessionId(url.streamSessionId())
        .build();
  }

  private StartPlaybackSessionCommand choosing(VideoQuality quality) {
    return StartPlaybackSessionCommand.builder()
        .playbackSessionId(UUID.randomUUID())
        .mediaFileId(auto.mediaFileId())
        .identity(auto.identity())
        .options(StreamingOptions.builder().quality(quality).build())
        .capabilityDeclaration(auto.capabilityDeclaration())
        .networkRoute(auto.networkRoute())
        .build();
  }

  // Both instances read one database and one media folder. The file has the size and the
  // modification time that the stored probe names.
  private void storeTheSource(MediaProbe source) throws IOException {
    var file = Files.write(directory.resolve("movie.mkv"), new byte[SOURCE_BYTES]);
    Files.setLastModifiedTime(file, FileTime.from(Instant.EPOCH));
    var mediaFile = first.getMediaFiles().findById(auto.mediaFileId()).orElseThrow();
    mediaFile.setFilepathUri(FilepathCodec.encode(file));
    Stream.of(first, second)
        .forEach(server -> {
          server.getMediaFiles().save(mediaFile);
          server.getProbes().setDefaultProbe(source);
        });
  }

  private static MediaProbe sdrH264() {
    return defaultProbeBuilder().audioChannels(OptionalInt.of(2)).build();
  }
}
