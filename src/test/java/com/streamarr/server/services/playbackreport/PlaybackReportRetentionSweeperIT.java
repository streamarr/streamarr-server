package com.streamarr.server.services.playbackreport;

import static com.streamarr.server.fixtures.PlaybackReportFixture.newReportBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static com.streamarr.server.support.PostgresLockTestSupport.waitersBehind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.playbackreport.MarkPlaybackReportReadRejection.PlaybackReportMissing;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Playback Report Retention Sweeper Integration Tests")
class PlaybackReportRetentionSweeperIT extends AbstractIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(10);
  private static final Duration RETENTION = Duration.ofDays(30);

  @Autowired private PlaybackReportRetentionSweeper sweeper;
  @Autowired private PlaybackReportAdministrationService playbackReports;
  @Autowired private PlaybackReportRepository repository;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private DataSource dataSource;
  @Autowired private AuthTestSupport auth;

  // Its threads name no actor, as the scheduler's.
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private TestIdentity viewer;
  private TestIdentity admin;

  @BeforeEach
  void createViewerAndServerAdmin() {
    viewer = auth.createIdentity();
    admin = auth.createAdminIdentity();
  }

  @AfterEach
  void deleteViewerAndServerAdmin() {
    executor.close();
    auth.deleteIdentity(viewer);
    auth.deleteIdentity(admin);
  }

  @Test
  @DisplayName("Should delete a report, read or unread, when 30 days have passed since the share")
  void shouldDeleteAReportReadOrUnreadWhenThirtyDaysHavePassedSinceTheShare() {
    var unread = shareAt(Instant.now().minus(RETENTION).minusSeconds(1));
    var read = shareAt(Instant.now().minus(RETENTION).minusSeconds(1));
    transactionTemplate.executeWithoutResult(_ -> repository.markRead(read, Instant.now()));
    var kept = shareAt(Instant.now().minus(RETENTION).plusSeconds(600));

    assertThat(executor.submit(sweeper::sweep)).succeedsWithin(BOUND);

    assertThat(repository.findById(unread)).isEmpty();
    assertThat(repository.findById(read)).isEmpty();
    assertThat(repository.findById(kept)).isPresent();
  }

  @Test
  @DisplayName("Should delete the other reports without waiting when another server deletes one")
  void shouldDeleteTheOtherReportsWithoutWaitingWhenAnotherServerDeletesOne() {
    var expired = Instant.now().minus(RETENTION);
    var held = shareAt(expired.minusSeconds(120));
    var free = shareAt(expired.minusSeconds(1));

    transactionTemplate.executeWithoutResult(_ -> {
      repository.deleteSharedBefore(expired.minusSeconds(60), 10, BOUND);

      assertThat(executor.submit(sweeper::sweep)).succeedsWithin(BOUND);

      assertThat(repository.findById(free)).isEmpty();
    });

    assertThat(repository.findById(held)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should tell the ServerAdmin that the report is gone when they mark it while a server"
          + " deletes it")
  void shouldTellTheServerAdminThatTheReportIsGoneWhenTheyMarkItWhileAServerDeletesIt() {
    var report = shareAt(Instant.now().minus(RETENTION).minusSeconds(1));
    var identity = auth.identityOf(admin);

    var marked =
        whileAnotherServerDeletesOldReports(
            () -> playbackReports.markPlaybackReportRead(identity, report));

    assertThat(marked)
        .succeedsWithin(BOUND)
        .satisfies(
            outcome -> assertThat(rejectionOf(outcome)).isEqualTo(new PlaybackReportMissing()));
  }

  @Test
  @DisplayName("Should delete the reports when a library removes their files at the same time")
  void shouldDeleteTheReportsWhenALibraryRemovesTheirFilesAtTheSameTime() {
    var expired = Instant.now().minus(RETENTION).minusSeconds(60);
    var firstFile = createMediaFile();
    var secondFile = createMediaFile();
    var first = shareAt(expired, firstFile);
    var second = shareAt(expired.plusSeconds(1), secondFile);

    // The sweep comes to the reports in the order opposite to that of the removed files.
    var swept =
        transactionTemplate.execute(_ -> {
          removeMediaFile(secondFile);
          var sweep = startAndAwaitEndOrLock(Executors.callable(sweeper::sweep));
          removeMediaFile(firstFile);
          return sweep;
        });

    assertThat(swept).succeedsWithin(BOUND);
    assertThat(repository.findById(first)).isEmpty();
    assertThat(repository.findById(second)).isEmpty();
  }

  /** Starts {@code task} after another server's deletion, which commits once the task waits. */
  private <T> Future<T> whileAnotherServerDeletesOldReports(Callable<T> task) {
    return transactionTemplate.execute(_ -> {
      repository.deleteSharedBefore(Instant.now().minus(RETENTION), 10, BOUND);
      return startAndAwaitEndOrLock(task);
    });
  }

  /** Returns once the task ended or waits for a lock that the calling transaction holds. */
  private <T> Future<T> startAndAwaitEndOrLock(Callable<T> task) {
    var ownPid = jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);
    var started = executor.submit(task);
    try (var observer = dataSource.getConnection()) {
      await()
          .atMost(BOUND)
          .until(() -> started.isDone() || waitersBehind(observer, ownPid, "%") > 0);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }

    return started;
  }

  private UUID createMediaFile() {
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    return mediaFileRepository
        .saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.UNMATCHED)
                .filename("report.mkv")
                .filepathUri("file:///library/" + UUID.randomUUID() + ".mkv")
                .build())
        .getId();
  }

  private void removeMediaFile(UUID mediaFileId) {
    mediaFileRepository.deleteById(mediaFileId);
    mediaFileRepository.flush();
  }

  private UUID shareAt(Instant sharedAt) {
    return shareAt(sharedAt, UUID.randomUUID());
  }

  private UUID shareAt(Instant sharedAt, UUID mediaFileId) {
    var report =
        newReportBuilder()
            .sharedAt(sharedAt)
            .profileId(viewer.profile().getId())
            .mediaFileId(mediaFileId)
            .build();
    return transactionTemplate.execute(_ -> repository.save(report));
  }
}
