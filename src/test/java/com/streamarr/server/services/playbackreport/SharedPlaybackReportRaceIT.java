package com.streamarr.server.services.playbackreport;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.unknownFiguresBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static com.streamarr.server.support.PostgresLockTestSupport.waitersBehind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.events.notification.TellNotificationEvent;
import com.streamarr.server.services.identity.AccountLifecycleService;
import com.streamarr.server.services.identity.ProfileManagerAdministrationService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.playbackreport.SharePlaybackReportRejection.PlaybackReportLimitReached;
import com.streamarr.server.services.streaming.PlaybackAuthorityGate;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.ProfileCastSupport;
import com.streamarr.server.support.TestFixtureWork;
import com.streamarr.server.support.WriterRace;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Shared Playback Report Race Integration Tests")
class SharedPlaybackReportRaceIT extends AbstractIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(10);

  @Autowired private PlaybackReportRepository repository;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private PlaybackAuthorityGate livePlaybackAuthority;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private DataSource dataSource;
  @Autowired private AuthTestSupport auth;
  @Autowired private ProfileCastSupport cast;
  @Autowired private AccountLifecycleService accountLifecycle;
  @Autowired private ProfileManagerAdministrationService profileManagement;

  // Its check runs between the read of the Profile and the insert of the report.
  private final FakePlaybackAuthorityGate authorityGate = new FakePlaybackAuthorityGate();
  private final ExecutorService executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
  private final CapturingEventPublisher notificationEvents = new CapturingEventPublisher();
  private AuthTestSupport.TestIdentity viewer;
  private MediaFile mediaFile;
  private PlaybackReportService service;
  private SharePlaybackReportCommand command;

  @BeforeEach
  void startPlayback() {
    viewer = auth.createIdentity();
    mediaFile = createMediaFile();
    startPlaybackUnder(authorityGate);
  }

  private void startPlaybackUnder(PlaybackAuthorityGate playbackAuthority) {
    var identity = auth.profileIdentityOf(viewer);
    var playbackSessions =
        playbackServiceBuilder(new FakeCreatingStreamingService())
            .authorityGate(playbackAuthority)
            .build();
    service =
        inItsOwnTransactions(
            new PlaybackReportService(
                new FakeAuthorizationService(identity),
                profileRepository,
                playbackSessions,
                repository,
                new PlaybackReportNotifications(
                    userAccountRepository, profileRepository, repository, notificationEvents),
                Clock.systemUTC(),
                new CapturingEventPublisher()));
    command = commandFor(playbackSessions, identity);
  }

  @AfterEach
  void deleteViewer() {
    executor.close();
    if (profileRepository.existsById(viewer.profile().getId())) {
      auth.deleteIdentity(viewer);
    }
  }

  @Test
  @DisplayName("Should store the report before the Profile goes when both happen at once")
  void shouldStoreTheReportBeforeTheProfileGoesWhenBothHappenAtOnce() {
    var deletion = new AtomicReference<Future<?>>();
    authorityGate.onNextCheck(() ->
        deletion.set(
            startAndAwaitEndOrLock(Executors.callable(() -> auth.deleteIdentity(viewer)))));

    var reportId = accepted(share());

    assertThat(deletion.get()).succeedsWithin(BOUND);
    assertThat(repository.findById(reportId)).isEmpty();
    assertThat(profileRepository.existsById(viewer.profile().getId())).isFalse();
  }

  @Test
  @DisplayName("Should answer that the viewer may not play when the Profile goes first")
  void shouldAnswerThatTheViewerMayNotPlayWhenTheProfileGoesFirst() {
    startPlaybackUnder(livePlaybackAuthority);

    var shared =
        transactionTemplate.execute(_ -> {
          auth.deleteIdentity(viewer);
          return startAndAwaitEndOrLock(this::share);
        });

    assertThat(shared)
        .failsWithin(BOUND)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(AuthenticationRequiredException.class);
  }

  // Two that both looked for the submission before either stored it would store two reports.
  @Test
  @DisplayName("Should make a resend wait for the first share when it comes before the answer")
  void shouldMakeAResendWaitForTheFirstShareWhenItComesBeforeTheAnswer() throws Exception {
    var resent = new AtomicReference<Future<UUID>>();
    authorityGate.onNextCheck(() -> {
      resent.set(startAndAwaitEndOrLock(() -> accepted(share())));
      assertThat(resent.get()).isNotDone();
    });

    var first = accepted(share());

    assertThat(resent.get()).succeedsWithin(BOUND);
    assertThat(resent.get().get()).isEqualTo(first);
  }

  @Test
  @DisplayName("Should store one report when two shares find room for one more")
  void shouldStoreOneReportWhenTwoSharesFindRoomForOneMore() throws Exception {
    IntStream.range(1, PlaybackReportService.MAXIMUM_REPORTS)
        .forEach(_ -> accepted(shareAnother()));
    var second = new AtomicReference<Future<Outcome<UUID, SharePlaybackReportRejection>>>();
    authorityGate.onNextCheck(() -> second.set(startAndAwaitEndOrLock(this::shareAnother)));

    accepted(shareAnother());

    assertThat(second.get()).succeedsWithin(BOUND);
    assertThat(rejectionOf(second.get().get())).isEqualTo(new PlaybackReportLimitReached());
  }

  // The deleted Account's invitation refers to the Profile, so its deletion checks the Profile.
  @Test
  @DisplayName(
      "Should let a ServerAdmin that was invited to manage the Profile delete their Account while it"
          + " shares a report")
  void shouldLetAServerAdminInvitedToManageTheProfileDeleteTheirAccountWhileItSharesAReport()
      throws Exception {
    var robin = cast.profileManagedBy(viewer, ProfileFixture.defaultProfileBuilder());
    var admins =
        Stream.of(serverAdminBeside(viewer), serverAdminBeside(viewer))
            .sorted(Comparator.comparing(admin -> admin.account().getId().toString()))
            .toList();
    var staying = admins.getFirst();
    var leaving = admins.getLast();
    invite(robin, leaving);
    viewer = auth.signInAgain(viewer.toBuilder().profile(robin).build());
    startPlaybackUnder(authorityGate);

    var ended =
        WriterRace.<Outcome<?, ?>, Outcome<?, ?>>builder()
            .jdbc(jdbcTemplate)
            .heldRow(
                RowLockTarget.builder()
                    .dataSource(dataSource)
                    .table("user_account")
                    .rowId(staying.account().getId())
                    .build())
            .first(this::share)
            .second(() -> accountLifecycle.deleteMyAccount(auth.freshIdentityOf(leaving), "DELETE"))
            .secondFinishesWithoutWaiting(true)
            .build()
            .run();

    assertThat(ended.first()).succeedsWithin(BOUND).isInstanceOf(Outcome.Accepted.class);
    assertThat(ended.second()).succeedsWithin(BOUND).isInstanceOf(Outcome.Accepted.class);
    assertThat(notificationEvents.getEventsOfType(TellNotificationEvent.class))
        .singleElement()
        .satisfies(told ->
            assertThat(told.recipients())
                .contains(RecipientReference.account(staying.account().getId()))
                .doesNotContain(RecipientReference.account(leaving.account().getId())));
  }

  private void invite(Profile profile, AuthTestSupport.TestIdentity invited) {
    var invitation =
        profileManagement.inviteProfileManager(
            auth.identityOf(viewer), profile.getId(), invited.account().getEmail());
    assertThat(invitation).isInstanceOf(Outcome.Accepted.class);
  }

  private AuthTestSupport.TestIdentity serverAdminBeside(AuthTestSupport.TestIdentity householdOf) {
    var member = auth.createHouseholdMemberIdentity(householdOf);
    transactionTemplate.executeWithoutResult(_ ->
        assertThat(userAccountRepository.tryGrantServerAdmin(member.account().getId())).isTrue());
    return member;
  }

  private Outcome<UUID, SharePlaybackReportRejection> share() {
    return share(command);
  }

  private Outcome<UUID, SharePlaybackReportRejection> shareAnother() {
    return share(command.toBuilder().submissionId(UUID.randomUUID()).build());
  }

  private Outcome<UUID, SharePlaybackReportRejection> share(SharePlaybackReportCommand shared) {
    return service.sharePlaybackReport(shared);
  }

  /** The service with the transactions that its annotations ask for, as Spring makes the bean. */
  private PlaybackReportService inItsOwnTransactions(PlaybackReportService target) {
    var proxy = new ProxyFactory(target);
    proxy.setProxyTargetClass(true);
    proxy.addAdvice(
        new TransactionInterceptor(
            (TransactionManager) transactionManager, new AnnotationTransactionAttributeSource()));
    return (PlaybackReportService) proxy.getProxy();
  }

  /**
   * Starts {@code task}, and returns once it ended or waits for a lock that the calling transaction
   * holds.
   */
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

  private SharePlaybackReportCommand commandFor(
      PlaybackSessionService playbackSessions, AuthenticatedIdentity identity) {
    var playing =
        acceptedPlayback(
            playbackSessions.start(
                startPlaybackBuilder().identity(identity).mediaFileId(mediaFile.getId()).build()));
    return SharePlaybackReportCommand.builder()
        .identity(identity)
        .playbackSessionId(playing.playbackSessionId())
        .streamSessionId(playing.currentFormatAttempt().streamSessionId())
        .submissionId(UUID.randomUUID())
        .note(Optional.empty())
        .player(unknownFiguresBuilder().build())
        .build();
  }

  private MediaFile createMediaFile() {
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    return mediaFileRepository.saveAndFlush(
        MediaFile.builder()
            .libraryId(library.getId())
            .status(MediaFileStatus.MATCHED)
            .filename("report.mkv")
            .filepathUri("file:///library/" + UUID.randomUUID() + ".mkv")
            .size(1234)
            .build());
  }
}
