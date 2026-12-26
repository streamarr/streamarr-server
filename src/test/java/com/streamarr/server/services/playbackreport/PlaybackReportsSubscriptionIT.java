package com.streamarr.server.services.playbackreport;

import static com.streamarr.server.fixtures.PlaybackReportFixture.newReportBuilder;
import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.playbackreport.DecidedPlaybackMessage;
import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MediaEntityFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.identity.HouseholdDeletionService;
import com.streamarr.server.services.identity.HouseholdDeletionService.DeleteLastAccountAndHouseholdCommand;
import com.streamarr.server.services.identity.ProfileAdministrationService;
import com.streamarr.server.services.identity.ProfileLifecycleService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangedEvent;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import com.streamarr.server.support.ProfileCastSupport;
import com.streamarr.server.support.StatementCount;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** An open list of playback reports stays current for each ServerAdmin (ADR 0088). */
@Tag("IntegrationTest")
@DisplayName("Playback Reports Subscription Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PlaybackReportsSubscriptionIT extends AbstractIntegrationTest {

  private static final String FIELD = "playbackReportsChanged";
  private static final String OPERATION = "reports";
  private static final String EDGE =
      "cursor orderKey node { id readAt note profileName media { ... on Movie { title } } }";
  private static final String SUBSCRIPTION =
      """
      subscription {
        playbackReportsChanged {
          unreadPlaybackReportCount
          playbackReports {
            ... on PlaybackReportEdge { %s }
            ... on RemovedFromList { nodeId }
          }
        }
      }
      """
          .formatted(EDGE);
  private static final String NOTIFICATIONS_SUBSCRIPTION =
      """
      subscription {
        notificationsChanged {
          unreadNotificationCount
          notifications {
            ... on NotificationEdge { node { id } }
            ... on RemovedFromList { nodeId }
          }
        }
      }
      """;
  private static final String QUERY =
      "query { unreadPlaybackReportCount playbackReports { edges { %s } } }".formatted(EDGE);

  @LocalServerPort private int port;

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport auth;
  @Autowired private ProfileCastSupport cast;
  @Autowired private UserAccountRepository accounts;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private PlaybackReportRepository reports;
  @Autowired private PlaybackReportAdministrationService playbackReports;
  @Autowired private PlaybackReportRetentionSweeper sweeper;
  @Autowired private PlaybackReportNotifications notifications;
  @Autowired private ProfileAdministrationService profileAdministration;
  @Autowired private ProfileLifecycleService profileLifecycle;
  @Autowired private HouseholdDeletionService householdDeletion;
  @Autowired private ApplicationEventPublisher events;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private StatementCount statementCount;

  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private final List<TestIdentity> identities = new ArrayList<>();
  private ActiveSubscriptions activeSubscriptions;
  private TestIdentity viewer;
  private TestIdentity admin;

  @BeforeEach
  void createViewerAndServerAdmin() {
    activeSubscriptions = new ActiveSubscriptions(meterRegistry);
    viewer = track(auth.createIdentity());
    admin = track(auth.createAdminIdentity());
  }

  @AfterEach
  void releaseResources() {
    sockets.forEach(GraphQlTransportWsTestClient::close);
    activeSubscriptions.awaitNoneActive();
    identities.reversed().forEach(auth::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should deliver the edge and the unread number that the queries return when a report is"
          + " shared and then marked read")
  void shouldDeliverTheEdgeAndTheUnreadNumberOfTheQueriesWhenAReportIsSharedAndThenMarkedRead()
      throws Exception {
    var socket = subscribedAs(admin);

    var report = share(viewer.profile());
    var shared = nextChange(socket);
    var listWhenShared = query();
    markRead(report);
    var read = nextChange(socket);
    var listWhenRead = query();

    assertThat(shared.path("unreadPlaybackReportCount").asInt()).isEqualTo(1);
    assertThat(shared.path("playbackReports")).isEqualTo(edgesOf(listWhenShared));
    assertThat(shared.at("/playbackReports/0/node/id").asString()).isEqualTo(report.toString());
    assertThat(shared.at("/playbackReports/0/node/readAt").isNull()).isTrue();
    assertThat(read.path("unreadPlaybackReportCount").asInt()).isZero();
    assertThat(read.path("playbackReports")).isEqualTo(edgesOf(listWhenRead));
    assertThat(read.at("/playbackReports/0/node/readAt").isString()).isTrue();
  }

  @Test
  @DisplayName("Should place the newer report first when a client sorts the edges by order key")
  void shouldPlaceTheNewerReportFirstWhenAClientSortsTheEdgesByOrderKey() {
    var socket = subscribedAs(admin);

    shareAt(viewer.profile(), Instant.now().minusSeconds(60));
    var orderKeyOfOlder = nextChange(socket).at("/playbackReports/0/orderKey").asString();
    share(viewer.profile());
    var orderKeyOfNewer = nextChange(socket).at("/playbackReports/0/orderKey").asString();

    assertThat(orderKeyOfNewer).isLessThan(orderKeyOfOlder);
  }

  @Test
  @DisplayName("Should deliver nothing when a report that was read is marked read again")
  void shouldDeliverNothingWhenAReportThatWasReadIsMarkedReadAgain() {
    var report = share(viewer.profile());
    markRead(report);
    var socket = subscribedAs(admin);

    markRead(report);
    var next = share(viewer.profile());

    assertThat(changedIds(nextChange(socket))).containsExactly(next.toString());
  }

  @Test
  @DisplayName("Should deliver nothing when the write rolls back")
  void shouldDeliverNothingWhenTheWriteRollsBack() {
    var report = share(viewer.profile());
    var socket = subscribedAs(admin);

    transactionTemplate.executeWithoutResult(transaction -> {
      markRead(report);
      transaction.setRollbackOnly();
    });
    var next = share(viewer.profile());

    assertThat(changedIds(nextChange(socket))).containsExactly(next.toString());
  }

  @Test
  @DisplayName(
      "Should deliver what each transaction changed on its own when one suspends the other")
  void shouldDeliverWhatEachTransactionChangedOnItsOwnWhenOneSuspendsTheOther() {
    var outerReports = IntStream.range(0, 2).mapToObj(_ -> share(viewer.profile())).toList();
    var innerReport = share(viewer.profile());
    var inner = new TransactionTemplate(transactionTemplate.getTransactionManager());
    inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    var socket = subscribedAs(admin);

    transactionTemplate.executeWithoutResult(_ -> {
      announce(outerReports.getFirst());
      inner.executeWithoutResult(_ -> announce(innerReport));
      announce(outerReports.getLast());
    });

    assertThat(changedIds(nextChange(socket))).containsExactly(innerReport.toString());
    assertThat(changedIds(nextChange(socket)))
        .containsExactlyElementsOf(outerReports.stream().map(UUID::toString).toList());
  }

  @Test
  @DisplayName("Should remove the reports from the list when their Profile is deleted")
  void shouldRemoveTheReportsFromTheListWhenTheirProfileIsDeleted() {
    var leaving = cast.unavailableProfileManagedBy(viewer, ProfileFixture.defaultProfileBuilder());
    var deleted = List.of(share(leaving).toString(), share(leaving).toString());
    share(viewer.profile());
    var socket = subscribedAs(admin);

    var outcome =
        profileAdministration.deleteProfile(auth.freshIdentityOf(viewer), leaving.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var change = nextChange(socket);
    assertThat(removedIds(change)).containsExactlyInAnyOrderElementsOf(deleted);
    assertThat(change.path("unreadPlaybackReportCount").asInt()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should remove the reports from the list when a ServerAdmin deletes their Profile")
  void shouldRemoveTheReportsFromTheListWhenAServerAdminDeletesTheirProfile() {
    var reported = cast.unavailableProfileManagedBy(viewer, ProfileFixture.defaultProfileBuilder());
    var deleted = share(reported);
    var socket = subscribedAs(admin);

    var outcome =
        profileLifecycle.administrativelyDeleteProfile(
            auth.freshIdentityOf(admin), reported.getId(), "abuse report");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(removedIds(nextChange(socket))).containsExactly(deleted.toString());
  }

  @Test
  @DisplayName(
      "Should remove several hundred reports in one change when the Household of their Profiles is"
          + " deleted")
  void shouldRemoveSeveralHundredReportsInOneChangeWhenTheHouseholdOfTheirProfilesIsDeleted() {
    var household = auth.createIdentity();
    var profiles =
        List.of(
            household.profile(),
            cast.profileManagedBy(household, ProfileFixture.defaultProfileBuilder()),
            cast.profileManagedBy(household, ProfileFixture.defaultProfileBuilder()));
    var deleted = profiles.stream().flatMap(profile -> shareMany(profile, 150)).toList();
    var socket = subscribedAs(admin);

    var outcome =
        householdDeletion.deleteLastAccountAndHousehold(
            auth.freshIdentityOf(admin),
            DeleteLastAccountAndHouseholdCommand.builder()
                .householdId(household.household().getId())
                .reason("moved out")
                .build());
    var next = share(viewer.profile());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(removedIds(nextChange(socket)))
        .hasSize(450)
        .containsExactlyInAnyOrderElementsOf(deleted.stream().map(UUID::toString).toList());
    assertThat(changedIds(nextChange(socket))).containsExactly(next.toString());
  }

  @Test
  @DisplayName("Should run as many statements for 300 reports as for one when pushing one change")
  void shouldRunAsManyStatementsFor300ReportsAsForOneWhenPushingOneChange() throws Exception {
    var one = shareMany(viewer.profile(), 1).toList();
    var many = shareMany(viewer.profile(), 300).toList();
    var socket = subscribedAs(admin);

    var forOne = statementCount.statementsWhile(() -> assertPushed(socket, one));
    var forMany = statementCount.statementsWhile(() -> assertPushed(socket, many));

    assertThat(forMany).isEqualTo(forOne);
  }

  @Test
  @DisplayName(
      "Should null the placements with an error and deliver the next change when the server cannot"
          + " read a report")
  void shouldNullThePlacementsAndDeliverTheNextChangeWhenTheServerCannotReadAReport() {
    var socket = subscribedAs(admin);

    var unreadable =
        storeAndAnnounce(
            newReportBuilder()
                .profileId(viewer.profile().getId())
                .decidedPlayback(new DecidedPlaybackMessage(new byte[] {1}))
                .build());
    var failed = socket.nextMessageFor(OPERATION).path("payload");
    transactionTemplate.executeWithoutResult(_ -> reports.markRead(unreadable, Instant.now()));
    var next = share(viewer.profile());

    assertThat(failed.at("/errors").valueStream())
        .as("errors in %s", failed)
        .singleElement()
        .satisfies(error ->
            assertThat(error.path("path").valueStream().map(JsonNode::asString))
                .containsExactly(FIELD, "playbackReports"));
    assertThat(failed.at("/data/%s/playbackReports".formatted(FIELD)).isNull()).isTrue();
    assertThat(failed.at("/data/%s/unreadPlaybackReportCount".formatted(FIELD)).asInt())
        .isEqualTo(1);
    assertThat(changedIds(nextChange(socket))).containsExactly(next.toString());
  }

  @Test
  @DisplayName("Should push nothing when the server deletes a report after 30 days")
  void shouldPushNothingWhenTheServerDeletesAReportAfterThirtyDays() {
    var expired =
        shareAt(viewer.profile(), Instant.now().minus(Duration.ofDays(30)).minusSeconds(1));
    var socket = subscribedAs(admin);

    sweeper.sweep();
    var next = share(viewer.profile());

    var change = nextChange(socket);
    assertThat(reports.findById(expired)).isEmpty();
    assertThat(changedIds(change)).containsExactly(next.toString());
    assertThat(change.path("unreadPlaybackReportCount").asInt()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should place and remove the Notification in an open list when a report is shared and the"
          + " server deletes it after 30 days")
  void shouldPlaceAndRemoveTheNotificationInAnOpenListWhenAReportIsSharedAndTheServerDeletesIt() {
    var socket = connect(auth.accountBearer(admin));
    socket.subscribe(OPERATION, NOTIFICATIONS_SUBSCRIPTION);
    activeSubscriptions.awaitCount("notificationsChanged", 1);
    var report =
        newReportBuilder()
            .profileId(viewer.profile().getId())
            .sharedAt(Instant.now().minus(Duration.ofDays(30)).minusSeconds(1))
            .build();

    transactionTemplate.executeWithoutResult(
        _ -> notifications.reportShared(reports.save(report), report));
    var told = notificationsChangeIn(socket);
    sweeper.sweep();
    var dismissed = notificationsChangeIn(socket);

    assertThat(told.path("unreadNotificationCount").asInt()).isEqualTo(1);
    var placed = told.at("/notifications/0/node/id").asString();
    assertThat(placed).isNotEmpty();
    assertThat(dismissed.path("unreadNotificationCount").asInt()).isZero();
    assertThat(dismissed.at("/notifications/0/nodeId").asString()).isEqualTo(placed);
  }

  private static JsonNode notificationsChangeIn(GraphQlTransportWsTestClient socket) {
    return socket.nextMessageFor(OPERATION).at("/payload/data/notificationsChanged");
  }

  @Test
  @DisplayName("Should refuse the operation when the caller may not read the reports")
  void shouldRefuseTheOperationWhenTheCallerMayNotReadTheReports() {
    for (var bearer : List.of(auth.profileBearer(viewer), auth.deviceBoundProfileBearer(admin))) {
      var socket = connect(bearer);

      socket.subscribe(OPERATION, SUBSCRIPTION);

      var refusal = socket.nextMessageFor(OPERATION);
      assertThat(refusal.at("/payload/errors/0/extensions/code").asString())
          .as("%s", refusal)
          .isEqualTo("FORBIDDEN");
      assertThat(socket.nextMessageFor(OPERATION).path("type").asString()).isEqualTo("complete");
    }

    assertThat(activeSubscriptions.count(FIELD)).isZero();
  }

  @Test
  @DisplayName(
      "Should end only the operation of the Account that is no ServerAdmin any more when a report"
          + " is shared")
  void shouldEndOnlyTheOperationOfTheAccountThatIsNoServerAdminAnyMoreWhenAReportIsShared() {
    var former = track(auth.createAdminIdentity());
    var socket = subscribedAs(admin);
    var formerSocket = subscribedAs(former);
    var account = accounts.findById(former.account().getId()).orElseThrow();
    account.setServerAdmin(false);
    accounts.saveAndFlush(account);

    var report = share(viewer.profile());

    var ending = formerSocket.nextMessageFor(OPERATION);
    assertThat(ending.path("type").asString()).as("%s", ending).isEqualTo("error");
    assertThat(ending.at("/payload/0/extensions/code").asString()).isEqualTo("FORBIDDEN");
    assertThat(changedIds(nextChange(socket))).containsExactly(report.toString());
    activeSubscriptions.awaitCount(FIELD, 1);
  }

  private void assertPushed(GraphQlTransportWsTestClient socket, List<UUID> changed) {
    transactionTemplate.executeWithoutResult(
        _ -> events.publishEvent(new PlaybackReportsChangedEvent(changed)));

    var edges = nextChange(socket).path("playbackReports");
    assertThat(edges.valueStream().map(edge -> edge.at("/node/media/title").asString()))
        .hasSize(changed.size())
        .containsOnly("Paged");
  }

  private UUID share(Profile profile) {
    return shareAt(profile, Instant.now());
  }

  private UUID shareAt(Profile profile, Instant sharedAt) {
    return storeAndAnnounce(
        newReportBuilder().profileId(profile.getId()).sharedAt(sharedAt).build());
  }

  private UUID storeAndAnnounce(NewPlaybackReport report) {
    return transactionTemplate.execute(_ -> {
      var id = reports.save(report);
      announce(id);
      return id;
    });
  }

  /** Stores reports, each about a movie of its own, and announces none. */
  private Stream<UUID> shareMany(Profile profile, int count) {
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    return transactionTemplate
        .execute(_ ->
            IntStream.range(0, count)
                .mapToObj(_ -> movieRepository.save(MediaEntityFixture.movieWithFile(library)))
                .toList()
                .stream()
                .map(movie -> movie.getFiles().iterator().next().getId())
                .map(mediaFileId ->
                    reports.save(
                        newReportBuilder()
                            .profileId(profile.getId())
                            .mediaFileId(mediaFileId)
                            .build()))
                .toList())
        .stream();
  }

  private void announce(UUID report) {
    events.publishEvent(new PlaybackReportsChangedEvent(List.of(report)));
  }

  private void markRead(UUID report) {
    assertThat(playbackReports.markPlaybackReportRead(auth.identityOf(admin), report))
        .isInstanceOf(Outcome.Accepted.class);
  }

  private JsonNode query() throws Exception {
    var body =
        mockMvc
            .perform(graphqlRequest(auth.accountBearer(admin), QUERY))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper.readTree(body).path("data");
  }

  private static JsonNode edgesOf(JsonNode data) {
    return data.at("/playbackReports/edges");
  }

  private static List<String> changedIds(JsonNode change) {
    return change
        .path("playbackReports")
        .valueStream()
        .map(placement -> placement.at("/node/id").asString())
        .toList();
  }

  private static List<String> removedIds(JsonNode change) {
    return change
        .path("playbackReports")
        .valueStream()
        .map(placement -> placement.path("nodeId").asString())
        .toList();
  }

  private static JsonNode nextChange(GraphQlTransportWsTestClient socket) {
    var message = socket.nextMessageFor(OPERATION);
    assertThat(message.path("type").asString()).as("%s", message).isEqualTo("next");
    assertThat(message.path("payload").has("errors")).as("errors in %s", message).isFalse();
    return message.at("/payload/data/" + FIELD);
  }

  private GraphQlTransportWsTestClient subscribedAs(TestIdentity identity) {
    var before = activeSubscriptions.count(FIELD);
    var socket = connect(auth.accountBearer(identity));
    socket.subscribe(OPERATION, SUBSCRIPTION);
    activeSubscriptions.awaitCount(FIELD, (int) before + 1);
    return socket;
  }

  private GraphQlTransportWsTestClient connect(String bearer) {
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, bearer);
    sockets.add(socket);
    return socket;
  }

  private TestIdentity track(TestIdentity identity) {
    identities.add(identity);
    return identity;
  }
}
