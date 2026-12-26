package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.reportFailed;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.reportProgress;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.reportStarted;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.startedJobs;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.stoppedJobAttempts;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.store;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.storeThrough;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED;
import static com.streamarr.transcode.v1.JobAttemptPurpose.JOB_ATTEMPT_PURPOSE_LEFT_VARIANT;
import static com.streamarr.transcode.v1.JobAttemptPurpose.JOB_ATTEMPT_PURPOSE_NEEDED_VARIANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.DescribeJobAttemptCommand;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptDescription;
import com.streamarr.transcode.v1.StartVariantCommand;
import com.streamarr.transcode.v1.VariantJob;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Job Attempt Description Tests")
class JobAttemptDescriptionTest {

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();

  @Test
  @DisplayName(
      "Should say that a seek waits until the first media segment is stored when the viewer seeks")
  void shouldSayThatASeekWaitsUntilTheFirstMediaSegmentIsStoredWhenTheViewerSeeks()
      throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.watching480p();

    try (var seek = playback.requesting(session, "480p/segment100.m4s")) {
      var job = startedJobs(worker).getLast();
      assertThat(descriptionsOf(worker, job))
          .extracting(JobAttemptDescription::getSeekWaitsForFirstMediaSegment)
          .containsExactly(true);

      store(worker, job, "segment100.m4s");

      assertThat(seek.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(descriptionsOf(worker, job))
          .extracting(JobAttemptDescription::getSeekWaitsForFirstMediaSegment)
          .containsExactly(true, false);
    }
  }

  @Test
  @DisplayName(
      "Should describe the earlier variant as left until the player has received a media segment of"
          + " the new variant when the player switches")
  void shouldDescribeTheEarlierVariantAsLeftUntilTheNewVariantDeliversWhenThePlayerSwitches()
      throws Exception {
    var worker = playback.connectDescribedWorker(2);
    var session = playback.playing480p(worker);
    var earlier = startedJobs(worker).getLast();

    try (var switching = playback.requesting(session, "1080p/segment1.m4s")) {
      var next = startedJobs(worker).getLast();
      assertThat(descriptionsOf(worker, earlier).getLast().getPurpose())
          .isEqualTo(JOB_ATTEMPT_PURPOSE_LEFT_VARIANT);
      assertThat(stoppedJobAttempts(worker)).isEmpty();

      store(worker, next, "segment1.m4s");
      switching.await(BOUND);

      assertThat(descriptionsOf(worker, next))
          .extracting(JobAttemptDescription::getPurpose)
          .containsOnly(JOB_ATTEMPT_PURPOSE_NEEDED_VARIANT);
      assertThat(stoppedJobAttempts(worker)).containsExactly(earlier.getJobAttemptId());
    }
  }

  // Until then the worker can still refuse it, and the left variant is all that the player has.
  @Test
  @DisplayName(
      "Should say that the requested variant runs only once its worker has confirmed the start when"
          + " the player switches")
  void shouldSayThatTheRequestedVariantRunsOnlyOnceItsWorkerHasConfirmedWhenThePlayerSwitches()
      throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var left = startedJobs(worker).getLast();
    var other = playback.connectDescribedWorker(1);

    try (var _ = playback.requesting(session, "1080p/segment1.m4s")) {
      assertThat(requestedVariantRuns(worker, left)).containsExactly(false);

      reportStarted(other, startedJobs(other).getLast());

      assertThat(requestedVariantRuns(worker, left)).containsExactly(false, true);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("endsOfAJobAttempt")
  @DisplayName(
      "Should say that the requested variant no longer runs when its job attempt ends and no"
          + " request waits for it")
  void shouldSayThatTheRequestedVariantNoLongerRunsWhenItsJobAttemptEndsWithoutAWaitingRequest(
      BiConsumer<ReportingWorker, VariantJob> end) throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var left = startedJobs(worker).getLast();
    var other = playback.connectDescribedWorker(1);
    try (var _ = playback.requesting(session, "1080p/segment1.m4s")) {
      reportStarted(other, startedJobs(other).getLast());
    }

    end.accept(other, startedJobs(other).getLast());

    assertThat(startedJobs(other)).as("nothing replaced the job attempt").hasSize(1);
    assertThat(requestedVariantRuns(worker, left)).containsExactly(false, true, false);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("endsOfAJobAttempt")
  @DisplayName(
      "Should say that the requested variant no longer runs when its job attempt ends while the"
          + " server still stores its media segment")
  void shouldSayThatTheRequestedVariantNoLongerRunsWhenItsJobAttemptEndsDuringAnUpload(
      BiConsumer<ReportingWorker, VariantJob> end) throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var left = startedJobs(worker).getLast();
    var other = playback.connectDescribedWorker(1);
    var starts = new StartedJobAttempts(other);
    try (var _ = playback.requesting(session, "1080p/segment1.m4s");
        var upload = playback.startStoring(starts.next(), "segment1.m4s")) {
      var saidThatItEnded =
          latchFor(
              worker, () -> requestedVariantRuns(worker, left).equals(List.of(false, true, false)));

      end.accept(other, startedJobs(other).getLast());

      // The request that the end wakes can be the one that sends the description.
      assertOpens(saidThatItEnded);
      assertThat(upload.isDone()).as("the store has answered").isFalse();
      playback.finishStoring();
    }
  }

  private static List<Named<BiConsumer<ReportingWorker, VariantJob>>> endsOfAJobAttempt() {
    return List.of(
        Named.of("the worker disconnects", (worker, _) -> worker.disconnect()),
        Named.of(
            "the job attempt fails",
            (worker, job) -> reportFailed(worker, job, JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED)),
        Named.of("the job attempt completes", FakeWorkerPlayback::reportCompleted),
        Named.of(
            "the worker stops the job attempt",
            (worker, job) -> worker.reportStopped(job.getJobAttemptId())));
  }

  // The requested variant's worker failed it, so stopping the left variant would leave nothing.
  @Test
  @DisplayName(
      "Should say that the requested variant no longer runs when its job attempt fails and no other"
          + " worker can run it")
  void shouldSayThatTheRequestedVariantNoLongerRunsWhenItsJobAttemptFails() throws Exception {
    var worker = playback.connectDescribedWorker(2);
    var session = playback.playing480p(worker);
    var earlier = startedJobs(worker).getLast();

    try (var switching = playback.requesting(session, "1080p/segment1.m4s")) {
      var requested = startedJobs(worker).getLast();
      reportStarted(worker, requested);
      reportFailed(worker, requested, JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH);

      assertThat(switching.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(descriptionsOf(worker, earlier).getLast().getPurpose())
          .isEqualTo(JOB_ATTEMPT_PURPOSE_LEFT_VARIANT);
      assertThat(requestedVariantRuns(worker, earlier)).containsExactly(false, true, false);
    }
  }

  @Test
  @DisplayName(
      "Should describe the variant as left after its start when the player's switch waits until that"
          + " start is sent")
  void shouldDescribeTheVariantAsLeftAfterItsStartWhenTheSwitchWaitsForThatStart()
      throws Exception {
    var connection = new PausingTransport();
    var worker = playback.connectDescribedWorker(2, connection);
    var session = playback.playing480p(worker);
    connection.pauseAt(EstablishWorkerSessionResponse::hasStartVariant);

    try (var seek = playback.startRequest(session, "480p/segment100.m4s")) {
      connection.awaitPausedCommand();
      try (var switching = playback.startRequest(session, "1080p/segment100.m4s")) {
        await().atMost(BOUND).until(switching::isWaiting);
        assertThat(startedJobs(worker)).as("the switch starts nothing yet").hasSize(1);
        connection.release();
        await().atMost(BOUND).until(switching::isAwaitingALatchWithDeadline);

        var relocated = startedJobs(worker).get(1);
        assertThat(descriptionsOf(worker, relocated))
            .extracting(JobAttemptDescription::getPurpose)
            .containsExactly(JOB_ATTEMPT_PURPOSE_NEEDED_VARIANT, JOB_ATTEMPT_PURPOSE_LEFT_VARIANT);
        assertThat(descriptionsOf(worker, relocated))
            .extracting(JobAttemptDescription::getRevision)
            .isSorted()
            .doesNotHaveDuplicates();
      }

      assertThat(seek.isDone()).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should start another viewer's variant on another worker when a description waits for a slow"
          + " connection")
  void shouldStartAnotherViewersVariantWhenADescriptionWaitsForASlowConnection() throws Exception {
    var slowConnection = new PausingTransport();
    var slow = playback.connectDescribedWorker(1, slowConnection);
    var session = playback.watching480p();
    slowConnection.pauseAt(EstablishWorkerSessionResponse::hasDescribeJobAttempt);
    var seek = playback.requesting(session, "480p/segment100.m4s");
    store(slow, startedJobs(slow).getLast(), "segment100.m4s");
    slowConnection.awaitPausedCommand();
    var other = playback.connectDescribedWorker(1);

    var started = BoundedTask.start(playback::watching480p);
    try (seek;
        started) {
      var another = started.await(BOUND);
      try (var request = playback.requesting(another, "480p/segment0.m4s")) {
        store(other, startedJobs(other).getLast(), "segment0.m4s");

        assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
        assertThat(seek.isDone()).isFalse();
      }

      slowConnection.release();
      assertThat(seek.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  // A worker reports on one thread, so a report that waited for another worker's connection would
  // hold up every later one. The viewer's old report is news for the slow worker.
  @ParameterizedTest(name = "{0}")
  @MethodSource("reportsAboutARunningJobAttempt")
  @DisplayName(
      "Should accept a worker's report when a description for another worker waits for a slow"
          + " connection")
  void shouldAcceptAWorkersReportWhenADescriptionForAnotherWorkerWaitsForASlowConnection(
      BiConsumer<ReportingWorker, VariantJob> report) throws Exception {
    var slowConnection = new PausingTransport();
    var playbackOnOtherThreads = FakeWorkerPlayback.describingOnOtherThreads();
    var slow = playbackOnOtherThreads.connectDescribedWorker(1, slowConnection);
    var session = playbackOnOtherThreads.playing480p(slow);
    var left = startedJobs(slow).getLast();
    var other = playbackOnOtherThreads.connectDescribedWorker(1);
    try (var _ = playbackOnOtherThreads.requesting(session, "1080p/segment1.m4s")) {
      var saidThePosition =
          latchFor(slow, () -> positionsOf(slow, left).getLast().equals("advancing 100s"));
      playbackOnOtherThreads.report(session, 100, PlaybackState.PLAYING);
      assertOpens(saidThePosition);
      playbackOnOtherThreads.clock().advance(Duration.ofSeconds(30).plusMillis(1));
      slowConnection.pauseAt(EstablishWorkerSessionResponse::hasDescribeJobAttempt);

      try {
        BoundedTask.runWithin(BOUND, () -> report.accept(other, startedJobs(other).getLast()));
        slowConnection.awaitPausedCommand();
      } finally {
        slowConnection.release();
      }
    }
  }

  /** Opens once the condition holds after a command that the worker got from now on. */
  private static CountDownLatch latchFor(ReportingWorker worker, BooleanSupplier condition) {
    var latch = new CountDownLatch(1);
    worker.onCommand(_ -> {
      if (condition.getAsBoolean()) {
        latch.countDown();
      }
    });
    return latch;
  }

  private static void assertOpens(CountDownLatch latch) throws InterruptedException {
    assertThat(latch.await(BOUND.toSeconds(), TimeUnit.SECONDS))
        .as("the worker got the expected description")
        .isTrue();
  }

  private static List<Named<BiConsumer<ReportingWorker, VariantJob>>>
      reportsAboutARunningJobAttempt() {
    return List.of(
        Named.of("the job attempt has started", FakeWorkerPlayback::reportStarted),
        Named.of("the job attempt has advanced", FakeWorkerPlayback::reportProgress),
        Named.of("the job attempt has completed", FakeWorkerPlayback::reportCompleted));
  }

  // A worker ignores revision 0, and applies only a revision higher than its last one.
  @Test
  @DisplayName(
      "Should count revisions up from a positive one when a stream session has several job"
          + " attempts")
  void shouldCountRevisionsUpFromAPositiveOneWhenAStreamSessionHasSeveralJobAttempts()
      throws Exception {
    var worker = playback.connectDescribedWorker(2);
    var session = playback.playing480p(worker);
    var first = startedJobs(worker).getLast();

    try (var _ = playback.requesting(session, "1080p/segment1.m4s")) {
      var second = startedJobs(worker).getLast();
      reportStarted(worker, second);

      assertThat(
              List.of(
                  descriptionsOf(worker, first).getFirst(),
                  descriptionsOf(worker, second).getFirst()))
          .as("the start commands")
          .extracting(JobAttemptDescription::getRevision)
          .allSatisfy(revision -> assertThat(revision).isPositive());
      assertThat(everyDescription(worker))
          .extracting(JobAttemptDescription::getRevision)
          .isSorted()
          .doesNotHaveDuplicates();
      assertThat(descriptionsOf(worker, first)).hasSizeGreaterThan(1);
    }
  }

  @Test
  @DisplayName("Should send no description when the worker does not say that it uses them")
  void shouldSendNoDescriptionWhenTheWorkerDoesNotSayThatItUsesThem() throws Exception {
    var worker = playback.connectUndescribedWorker(2);
    var session = playback.playing480p(worker);

    try (var seek = playback.requesting(session, "480p/segment100.m4s");
        var _ = playback.requesting(session, "1080p/segment100.m4s")) {
      assertThat(seek.isDone()).isFalse();
      assertThat(startedJobs(worker)).hasSize(3);
      assertThat(worker.commands())
          .noneMatch(EstablishWorkerSessionResponse::hasDescribeJobAttempt)
          .filteredOn(EstablishWorkerSessionResponse::hasStartVariant)
          .noneMatch(command -> command.getStartVariant().hasDescription());
    }
  }

  @Test
  @DisplayName("Should tell the worker that it describes job attempts when the worker registers")
  void shouldTellTheWorkerThatItDescribesJobAttemptsWhenTheWorkerRegisters() {
    var worker = playback.connectUndescribedWorker(1);

    assertThat(worker.commands().getFirst().getSessionAccepted().getDescribesJobAttempts())
        .isTrue();
  }

  @Test
  @DisplayName(
      "Should give no position when the player has requested no media and reported no position")
  void shouldGiveNoPositionWhenThePlayerHasRequestedNoMediaAndReportedNoPosition() {
    var worker = playback.connectDescribedWorker(1);

    playback.watching480p();

    assertThat(positionsOf(worker, startedJobs(worker).getLast())).containsExactly("unknown");
  }

  @Test
  @DisplayName("Should give the end of the requested media when the viewer skips ahead")
  void shouldGiveTheEndOfTheRequestedMediaWhenTheViewerSkipsAhead() throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    storeThrough(worker, job, 5);

    playback.fetch(session, "480p/segment4.m4s");

    assertThat(startedJobs(worker)).containsExactly(job);
    assertThat(positionsOf(worker, job))
        .containsExactly("unknown", "advancing 6s", "advancing 30s");
  }

  @Test
  @DisplayName(
      "Should give the position of the seek when the viewer seeks back within stored media")
  void shouldGiveThePositionOfTheSeekWhenTheViewerSeeksBackWithinStoredMedia() throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    storeThrough(worker, job, 9);
    playback.fetch(session, "480p/segment9.m4s");

    playback.fetch(session, "480p/segment2.m4s");

    assertThat(startedJobs(worker)).containsExactly(job);
    assertThat(positionsOf(worker, job).getLast()).isEqualTo("advancing 18s");
  }

  // The segment before the job attempt's start is one segment behind the furthest requested one.
  @Test
  @DisplayName(
      "Should give the position of the seek when the viewer seeks back by one media segment")
  void shouldGiveThePositionOfTheSeekWhenTheViewerSeeksBackByOneMediaSegment() throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    try (var seek = playback.requesting(session, "480p/segment100.m4s")) {
      store(worker, startedJobs(worker).getLast(), "segment100.m4s");
      seek.await(BOUND);
    }

    try (var _ = playback.requesting(session, "480p/segment99.m4s")) {
      assertThat(positionsOf(worker, startedJobs(worker).getLast()))
          .containsExactly("advancing 600s");
    }
  }

  @Test
  @DisplayName("Should count an audio rendition's media when the player requests it further ahead")
  void shouldCountAnAudioRenditionsMediaWhenThePlayerRequestsItFurtherAhead() throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();

    try (var _ = playback.requestingAudio(session, 1, "segment3.m4s")) {
      assertThat(positionsOf(worker, job).getLast()).isEqualTo("advancing 24s");
    }
  }

  @Test
  @DisplayName(
      "Should keep the position of the furthest media when video and audio requests alternate far"
          + " apart")
  void shouldKeepThePositionOfTheFurthestMediaWhenVideoAndAudioRequestsAlternateFarApart()
      throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    storeThrough(worker, job, 3);
    try (var _ = playback.requestingAudio(session, 1, "segment5.m4s")) {
      var described = positionsOf(worker, job);

      playback.fetch(session, "480p/segment1.m4s");

      assertThat(described).endsWith("advancing 36s");
      assertThat(positionsOf(worker, job)).isEqualTo(described);
    }
  }

  // A player that switches its audio track there and back fetches the audio again from where it
  // plays. The viewer has not sought.
  @Test
  @DisplayName(
      "Should keep the position of the furthest video when the player requests earlier audio again")
  void shouldKeepThePositionOfTheFurthestVideoWhenThePlayerRequestsEarlierAudioAgain()
      throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    storeThrough(worker, job, 9);
    playback.fetch(session, "480p/segment9.m4s");

    try (var _ = playback.requestingAudio(session, 1, "segment8.m4s");
        var _ = playback.requestingAudio(session, 1, "segment3.m4s")) {
      assertThat(positionsOf(worker, job).getLast()).isEqualTo("advancing 60s");
    }
  }

  @Test
  @DisplayName(
      "Should keep the position of the furthest audio when the player requests earlier audio again")
  void shouldKeepThePositionOfTheFurthestAudioWhenThePlayerRequestsEarlierAudioAgain()
      throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    storeThrough(worker, job, 9);

    try (var _ = playback.requestingAudio(session, 1, "segment8.m4s");
        var _ = playback.requestingAudio(session, 1, "segment3.m4s")) {
      assertThat(positionsOf(worker, job)).endsWith("advancing 54s");
    }
  }

  @Test
  @DisplayName("Should keep the reported position when the player requests earlier audio again")
  void shouldKeepTheReportedPositionWhenThePlayerRequestsEarlierAudioAgain() throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    storeThrough(worker, job, 9);

    try (var _ = playback.requestingAudio(session, 1, "segment8.m4s")) {
      playback.report(session, 70, PlaybackState.PAUSED);
      playback.clock().advance(Duration.ofSeconds(1));

      try (var _ = playback.requestingAudio(session, 1, "segment3.m4s")) {
        assertThat(positionsOf(worker, job)).endsWith("standing 70s");
      }
    }
  }

  @Test
  @DisplayName(
      "Should give the position of the seek when an audio request moves the job attempt back")
  void shouldGiveThePositionOfTheSeekWhenAnAudioRequestMovesTheJobAttemptBack() throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);

    try (var _ = playback.requestingAudio(session, 1, "segment100.m4s");
        var _ = playback.requestingAudio(session, 1, "segment50.m4s")) {
      assertThat(startedJobs(worker)).hasSize(3);
      assertThat(positionsOf(worker, startedJobs(worker).getLast()))
          .containsExactly("advancing 306s");
    }
  }

  @Test
  @DisplayName("Should give a standing position when the viewer pauses and an advancing one after")
  void shouldGiveAStandingPositionWhenTheViewerPausesAndAnAdvancingOneAfter() throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    playback.clock().advance(Duration.ofSeconds(4));

    playback.report(session, 3, PlaybackState.PAUSED);
    playback.clock().advance(Duration.ofMinutes(10));
    playback.report(session, 3, PlaybackState.PLAYING);

    assertThat(positionsOf(worker, job))
        .containsExactly("unknown", "advancing 6s", "standing 6s", "advancing 6s");
  }

  // A stream session that moved here from another server instance has no request here yet.
  @Test
  @DisplayName("Should give the reported position when it is further than the requested media")
  void shouldGiveTheReportedPositionWhenItIsFurtherThanTheRequestedMedia() throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);

    playback.report(session, 40, PlaybackState.PLAYING);

    assertThat(positionsOf(worker, startedJobs(worker).getLast()).getLast())
        .isEqualTo("advancing 40s");
  }

  @Test
  @DisplayName("Should ignore an earlier report when the viewer has sought back since")
  void shouldIgnoreAnEarlierReportWhenTheViewerHasSoughtBackSince() throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    storeThrough(worker, job, 9);
    playback.fetch(session, "480p/segment9.m4s");
    playback.report(session, 70, PlaybackState.PLAYING);
    playback.clock().advance(Duration.ofSeconds(1));

    playback.fetch(session, "480p/segment0.m4s");

    assertThat(positionsOf(worker, job).getLast()).isEqualTo("advancing 6s");
  }

  // Two reports at once can reach the workers in the other order, and the first one to get there
  // already holds the latest position.
  @Test
  @DisplayName(
      "Should keep the position of the seek when the server announces an earlier report only after"
          + " the seek")
  void shouldKeepThePositionOfTheSeekWhenTheServerAnnouncesAnEarlierReportAfterTheSeek()
      throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    storeThrough(worker, job, 9);
    playback.fetch(session, "480p/segment9.m4s");
    playback.report(session, 70, PlaybackState.PAUSED);
    playback.clock().advance(Duration.ofSeconds(1));
    playback.fetch(session, "480p/segment0.m4s");
    playback.clock().advance(Duration.ofSeconds(1));

    playback.announceAReport(session);

    assertThat(positionsOf(worker, job)).endsWith("standing 70s", "standing 6s");
  }

  @Test
  @DisplayName("Should ignore a playing viewer's report when it is older than 30 s")
  void shouldIgnoreAPlayingViewersReportWhenItIsOlderThanThirtySeconds() throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    storeThrough(worker, job, 1);
    playback.report(session, 100, PlaybackState.PLAYING);
    playback.clock().advance(Duration.ofSeconds(30).plusMillis(1));

    playback.fetch(session, "480p/segment1.m4s");

    assertThat(positionsOf(worker, job).getLast()).isEqualTo("advancing 12s");
  }

  // Without a request or a report of the player, only the worker's own reports reach the server.
  @Test
  @DisplayName(
      "Should correct the position when the job attempt advances after a playing viewer's report has"
          + " become too old")
  void shouldCorrectThePositionWhenTheJobAttemptAdvancesAfterThePlayingViewersReportBecameTooOld()
      throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    playback.report(session, 100, PlaybackState.PLAYING);
    playback.clock().advance(Duration.ofSeconds(31));

    reportProgress(worker, job);

    assertThat(positionsOf(worker, job)).endsWith("advancing 100s", "advancing 6s");
  }

  @Test
  @DisplayName("Should give the end of the requested media when the viewer stops")
  void shouldGiveTheEndOfTheRequestedMediaWhenTheViewerStops() throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);

    playback.report(session, 100, PlaybackState.STOPPED);

    assertThat(positionsOf(worker, startedJobs(worker).getLast()).getLast())
        .isEqualTo("standing 6s");
  }

  @Test
  @DisplayName(
      "Should give the standing position after the start when the viewer pauses while the start is"
          + " on its way")
  void shouldGiveTheStandingPositionAfterTheStartWhenTheViewerPausesDuringTheStart()
      throws Exception {
    var connection = new PausingTransport();
    var worker = playback.connectDescribedWorker(1, connection);
    var session = playback.playing480p(worker);
    connection.pauseAt(EstablishWorkerSessionResponse::hasStartVariant);

    try (var seek = playback.startRequest(session, "480p/segment100.m4s")) {
      connection.awaitPausedCommand();
      playback.report(session, 600, PlaybackState.PAUSED);
      connection.release();
      await().atMost(BOUND).until(seek::isAwaitingALatchWithDeadline);

      assertThat(positionsOf(worker, startedJobs(worker).getLast()))
          .containsExactly("advancing 606s", "standing 606s");
    }
  }

  @Test
  @DisplayName(
      "Should send the newest description last when the viewer pauses while another description is"
          + " being sent")
  void shouldSendTheNewestDescriptionLastWhenTheViewerPausesWhileAnotherIsBeingSent()
      throws Exception {
    var connection = new PausingTransport();
    var worker = playback.connectDescribedWorker(1, connection);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    connection.pauseAt(EstablishWorkerSessionResponse::hasDescribeJobAttempt);

    try (var earlier =
        BoundedTask.start(() -> playback.report(session, 40, PlaybackState.PLAYING))) {
      connection.awaitPausedCommand();
      try (var later =
          BoundedTask.start(() -> playback.report(session, 40, PlaybackState.PAUSED))) {
        await().atMost(BOUND).until(later::isBlockedOnAMonitor);
        connection.release();
        earlier.await(BOUND);
        later.await(BOUND);
      }
    }

    assertThat(positionsOf(worker, job)).endsWith("advancing 40s", "standing 40s");
    assertThat(descriptionsOf(worker, job))
        .extracting(JobAttemptDescription::getRevision)
        .isSorted()
        .doesNotHaveDuplicates();
  }

  // Requests come one segment duration apart, so the position that the worker moves with its own
  // clock never leaves the limits.
  @Test
  @DisplayName(
      "Should correct the position only past a limit when the viewer plays for ten minutes at a"
          + " steady pace")
  void shouldCorrectThePositionOnlyPastALimitWhenTheViewerPlaysForTenMinutesAtASteadyPace()
      throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    storeThrough(worker, job, 103);
    var described = descriptionsOf(worker, job).size();

    for (var index = 1; index <= 100; index++) {
      playback.clock().advance(Duration.ofSeconds(6));
      playback.fetch(session, "480p/segment" + index + ".m4s");
      playback.report(session, 6 * index - 5, PlaybackState.PLAYING);
    }

    assertThat(descriptionsOf(worker, job)).hasSize(described);
    playback.clock().advance(Duration.ofSeconds(4));
    playback.fetch(session, "480p/segment101.m4s");
    assertThat(descriptionsOf(worker, job))
        .as("2 s further is within the limit")
        .hasSize(described);
    playback.clock().advance(Duration.ofMillis(5999));
    playback.fetch(session, "480p/segment102.m4s");
    assertThat(positionsOf(worker, job).subList(described, described + 1))
        .as("more than 2 s further")
        .containsExactly("advancing 618s");
  }

  @Test
  @DisplayName("Should correct the position when the viewer is more than 8 s behind")
  void shouldCorrectThePositionWhenTheViewerIsMoreThanEightSecondsBehind() throws Exception {
    var worker = playback.connectDescribedWorker(1);
    var session = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    playback.clock().advance(Duration.ofSeconds(8));

    playback.report(session, 0, PlaybackState.PLAYING);
    assertThat(positionsOf(worker, job)).endsWith("advancing 6s").hasSize(2);
    playback.clock().advance(Duration.ofMillis(1));
    playback.report(session, 0, PlaybackState.PLAYING);

    assertThat(positionsOf(worker, job)).endsWith("advancing 6s").hasSize(3);
  }

  /** What the server said about the job attempt, first in its start command. */
  private static List<JobAttemptDescription> descriptionsOf(
      ReportingWorker worker, VariantJob job) {
    return worker.commands().stream()
        .flatMap(command ->
            switch (command.getCommandCase()) {
              case START_VARIANT ->
                  Stream.of(command.getStartVariant())
                      .filter(start -> start.getJob().equals(job))
                      .map(StartVariantCommand::getDescription);
              case DESCRIBE_JOB_ATTEMPT ->
                  Stream.of(command.getDescribeJobAttempt())
                      .filter(again -> again.getJobAttemptId().equals(job.getJobAttemptId()))
                      .map(DescribeJobAttemptCommand::getDescription);
              default -> Stream.empty();
            })
        .toList();
  }

  /** What the server said about every job attempt, in the order in which the worker got it. */
  private static List<JobAttemptDescription> everyDescription(ReportingWorker worker) {
    return worker.commands().stream()
        .flatMap(command ->
            switch (command.getCommandCase()) {
              case START_VARIANT -> Stream.of(command.getStartVariant().getDescription());
              case DESCRIBE_JOB_ATTEMPT ->
                  Stream.of(command.getDescribeJobAttempt().getDescription());
              default -> Stream.empty();
            })
        .toList();
  }

  /** What each description of the left variant says about the variant that the player requests. */
  private static List<Boolean> requestedVariantRuns(ReportingWorker worker, VariantJob left) {
    return descriptionsOf(worker, left).stream()
        .filter(description -> description.getPurpose() == JOB_ATTEMPT_PURPOSE_LEFT_VARIANT)
        .map(JobAttemptDescription::getRequestedVariantRuns)
        .toList();
  }

  /** Where each description places the viewer. */
  private static List<String> positionsOf(ReportingWorker worker, VariantJob job) {
    return descriptionsOf(worker, job).stream()
        .map(description ->
            switch (description.getViewerPositionCase()) {
              case ADVANCING_MEDIA_TIME ->
                  "advancing " + inSeconds(description.getAdvancingMediaTime());
              case STANDING_MEDIA_TIME ->
                  "standing " + inSeconds(description.getStandingMediaTime());
              case VIEWERPOSITION_NOT_SET -> "unknown";
            })
        .toList();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static String inSeconds(com.google.protobuf.Duration mediaTime) {
    assertThat(mediaTime.getNanos()).isZero();
    return mediaTime.getSeconds() + "s";
  }
}
