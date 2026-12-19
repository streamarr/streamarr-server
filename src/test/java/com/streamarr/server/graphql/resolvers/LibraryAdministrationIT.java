package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.support.AuthTestSupport.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.config.LibraryOperationScheduler;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.auth.SystemActor;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.media.ArtworkSources;
import com.streamarr.server.domain.media.ArtworkTarget;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.ImageSource.TmdbImageSource;
import com.streamarr.server.domain.media.ImageType;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.NewArtworkRequest;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.task.ProbeAttemptFailure;
import com.streamarr.server.domain.task.ProbeInputs;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.media.ArtworkRequestRepository;
import com.streamarr.server.repositories.media.ArtworkRequestRepository.SavedArtworkRequest;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.events.library.LibraryRemovedEvent;
import com.streamarr.server.services.events.library.ScanEndedEvent;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.library.LibraryOperationService;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.PostgresLockProbe;
import com.streamarr.server.support.TestFixtureWork;
import jakarta.persistence.EntityManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Library administration is decided by Cedar from the Account's live ServerAdmin authority (ADR
 * 0025), never the token's role claim.
 */
@Tag("IntegrationTest")
@DisplayName("Library Administration Integration Tests")
@Import(LibraryAdministrationIT.LibraryEventListenerConfig.class)
// addLibrary accepts only folders in the media root; @TempDir folders sit in java.io.tmpdir.
@TestPropertySource(properties = "streaming.remote.source-root=${java.io.tmpdir}")
class LibraryAdministrationIT extends AbstractIntegrationTest {

  private static final long BOUND_SECONDS = 10;

  private static final ProbeInputs PROBE_INPUTS =
      new ProbeInputs(
          new SourceFileSnapshot(1234, Instant.parse("2026-12-01T12:00:00Z")),
          ProbeVersion.CURRENT);

  @TestConfiguration(proxyBeanMethods = false)
  static class LibraryEventListenerConfig {

    @Bean
    BlockingLibraryRemovalListener blockingLibraryRemovalListener() {
      return new BlockingLibraryRemovalListener();
    }

    @Bean
    ScanEndedListener scanEndedListener() {
      return new ScanEndedListener();
    }
  }

  static class ScanEndedListener {

    private final Map<UUID, CompletableFuture<Void>> endedScans = new ConcurrentHashMap<>();

    CompletableFuture<Void> scanEnded(UUID libraryId) {
      return endedScans.computeIfAbsent(libraryId, _ -> new CompletableFuture<>());
    }

    /** Waits for the end of the library's next scan, once its earlier scan has ended. */
    CompletableFuture<Void> nextScanEnded(UUID libraryId) {
      var next = new CompletableFuture<Void>();
      endedScans.put(libraryId, next);
      return next;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void onScanEnded(ScanEndedEvent event) {
      scanEnded(event.libraryId()).complete(null);
    }
  }

  static class BlockingLibraryRemovalListener {

    private final AtomicReference<RemovalGate> gate = new AtomicReference<>();

    RemovalGate holdBeforeCommit() {
      var next = new RemovalGate(new CountDownLatch(1), new CountDownLatch(1));
      if (!gate.compareAndSet(null, next)) {
        throw new IllegalStateException("Library removal is already held.");
      }
      return next;
    }

    void release() {
      var current = gate.getAndSet(null);
      if (current != null) {
        current.release().countDown();
      }
    }

    @EventListener
    void onLibraryRemoved(LibraryRemovedEvent event) {
      var current = gate.get();
      if (current == null) {
        return;
      }
      current.reached().countDown();
      await(current.release());
    }

    private static void await(CountDownLatch latch) {
      try {
        if (!latch.await(BOUND_SECONDS, TimeUnit.SECONDS)) {
          throw new IllegalStateException("Library removal gate was never released.");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while holding library removal.", e);
      }
    }
  }

  record RemovalGate(CountDownLatch reached, CountDownLatch release) {}

  @Autowired private MockMvc mockMvc;

  @Autowired private AuthTestSupport authTestSupport;

  @Autowired private LibraryRepository libraryRepository;

  @Autowired private UserAccountRepository userAccountRepository;

  @Autowired private BlockingLibraryRemovalListener blockingLibraryRemovalListener;

  @Autowired private EntityManager entityManager;

  @Autowired private JdbcTemplate jdbcTemplate;

  @Autowired private TransactionTemplate transactionTemplate;

  @Autowired private ScanEndedListener scanEndedListener;

  @Autowired private LibraryOperationScheduler libraryOperationScheduler;

  @Autowired private LibraryOperationService libraryOperationService;

  @Autowired private MovieRepository movieRepository;

  @Autowired private MediaFileRepository mediaFileRepository;

  @Autowired private MediaFileContainerInfoRepository probeOutcomes;

  @Autowired private ArtworkRequestRepository artworkRequests;

  @TempDir Path libraryDirectory;

  private AuthTestSupport.TestIdentity identity;

  @AfterEach
  void deleteIdentity() {
    blockingLibraryRemovalListener.release();
    if (identity != null) {
      authTestSupport.deleteIdentity(identity);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "mutation { removeLibrary(input: {libraryId: \\\"58edcb42-4c93-4a05-876f-c48e0c48ff30\\\"})"
            + " { removedLibraryId } }",
        "mutation { startLibraryScan(input: {libraryId: \\\"58edcb42-4c93-4a05-876f-c48e0c48ff30\\\"})"
            + " { library { id } } }",
        "mutation { startLibraryRefresh(input: {libraryId:"
            + " \\\"58edcb42-4c93-4a05-876f-c48e0c48ff30\\\"}) { library { id } } }",
        "mutation { stopLibraryScan(input: {libraryId: \\\"58edcb42-4c93-4a05-876f-c48e0c48ff30\\\"})"
            + " { library { id } } }",
        "mutation { stopLibraryRefresh(input: {libraryId:"
            + " \\\"58edcb42-4c93-4a05-876f-c48e0c48ff30\\\"}) { library { id } } }",
        "mutation { addLibrary(input: {name: \\\"Denied\\\", filepath: \\\"file:///denied\\\","
            + " type: MOVIE, backend: LOCAL}) { library { id } } }"
      })
  @DisplayName("Should deny library administration when the Account is not a ServerAdmin")
  void shouldDenyLibraryAdministrationWhenAccountIsNotServerAdmin(String mutation)
      throws Exception {
    identity = authTestSupport.createIdentity();

    postGraphQl(mutation, authTestSupport.profileBearer(identity))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors[0].extensions.code").value("FORBIDDEN"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "mutation { startLibraryScan(input: {libraryId: \\\"%s\\\"}) { library { id } } }",
        "mutation { startLibraryRefresh(input: {libraryId: \\\"%s\\\"}) { library { id } } }",
        "mutation { stopLibraryScan(input: {libraryId: \\\"%s\\\"}) { library { id } } }",
        "mutation { stopLibraryRefresh(input: {libraryId: \\\"%s\\\"}) { library { id } } }",
        "mutation { removeLibrary(input: {libraryId: \\\"%s\\\"}) { removedLibraryId } }",
        "mutation { addLibrary(input: {name: \\\"Denied\\\", filepath: \\\"file:///denied\\\","
            + " type: MOVIE, backend: LOCAL}) { library { id } } }"
      })
  @DisplayName(
      "Should refuse library administration with FORBIDDEN and leave the libraries unchanged when"
          + " the ServerAdmin's session is device-bound")
  void shouldRefuseLibraryAdministrationWhenServerAdminsSessionIsDeviceBound(String mutation)
      throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var librariesBefore = libraryRepository.count();

    try {
      postGraphQl(
              mutation.formatted(library.getId()),
              authTestSupport.deviceBoundProfileBearer(identity))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors[0].extensions.code").value("FORBIDDEN"));

      assertThat(libraryRepository.findById(library.getId()))
          .hasValueSatisfying(
              stored -> assertThat(stored.getStatus()).isEqualTo(library.getStatus()));
      assertThat(libraryRepository.count()).isEqualTo(librariesBefore);
      assertThat(libraryOperationsOf(library.getId())).isZero();
    } finally {
      libraryRepository.deleteById(library.getId());
    }
  }

  @Test
  @DisplayName("Should return the library's administration when a ServerAdmin reads the library")
  void shouldReturnLibrarysAdministrationWhenServerAdminReadsLibrary() throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var library = saveLibraryNamed("Administered", libraryDirectory);

    try {
      postGraphQl(
              libraryAdministrationQuery(library.getId()), authTestSupport.profileBearer(identity))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors").doesNotExist())
          .andExpect(jsonPath("$.data.library.name").value("Administered"))
          .andExpect(
              jsonPath("$.data.library.administration.filepathUri").value(library.getFilepathUri()))
          .andExpect(jsonPath("$.data.library.administration.status").value("HEALTHY"))
          .andExpect(jsonPath("$.data.library.administration.currentOperation").value(nullValue()))
          .andExpect(jsonPath("$.data.library.administration.operations.edges").isEmpty())
          .andExpect(
              jsonPath("$.data.library.administration.operations.pageInfo.hasNextPage")
                  .value(false));
    } finally {
      libraryRepository.deleteById(library.getId());
    }
  }

  @Test
  @DisplayName(
      "Should show the ServerAdmin's scan as current while it runs and stops, then in the history,"
          + " and start and stop the library's next scan once it ends")
  void shouldShowTheServerAdminsScanAsCurrentWhileItRunsAndStopsThenInTheHistory()
      throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var adminToken = authTestSupport.profileBearer(identity);
    var requester = identity.account().getId().toString();
    var library = saveLibraryNamed("History", libraryDirectory);
    var administration = "$.data.library.administration";

    try {
      // The stopped scheduler keeps the scan open until the test starts the scheduler.
      libraryOperationScheduler.stop();
      var firstEnded = scanEndedListener.scanEnded(library.getId());
      postGraphQl(startLibraryScanMutation(library.getId()), adminToken);
      var running = libraryOperations(library.getId(), adminToken);
      var firstScan = JsonPath.<String>read(running, administration + ".currentOperation.id");
      postGraphQl(stopLibraryMutation("stopLibraryScan", library.getId()), adminToken);
      var stopping = libraryOperations(library.getId(), adminToken);
      libraryOperationScheduler.start();
      firstEnded.get(BOUND_SECONDS, TimeUnit.SECONDS);
      var idle = libraryOperations(library.getId(), adminToken);

      libraryOperationScheduler.stop();
      var secondEnded = scanEndedListener.nextScanEnded(library.getId());
      postGraphQl(startLibraryScanMutation(library.getId()), adminToken)
          .andExpect(
              jsonPath("$.data.startLibraryScan.library.administration.status").value("SCANNING"));
      postGraphQl(stopLibraryMutation("stopLibraryScan", library.getId()), adminToken)
          .andExpect(
              jsonPath("$.data.stopLibraryScan.library.administration.status").value("STOPPING"))
          .andExpect(jsonPath("$.data.stopLibraryScan.userErrors").isEmpty());
      var secondScan =
          JsonPath.<String>read(
              libraryOperations(library.getId(), adminToken),
              administration + ".currentOperation.id");
      libraryOperationScheduler.start();
      secondEnded.get(BOUND_SECONDS, TimeUnit.SECONDS);
      var afterSecond = libraryOperations(library.getId(), adminToken);

      assertThat(JsonPath.<Map<String, Object>>read(running, administration + ".currentOperation"))
          .containsEntry("kind", "SCAN")
          .containsEntry("requestedBy", requester)
          .containsEntry("endedOn", null)
          .containsEntry("conclusion", null);
      assertThat(JsonPath.<List<Object>>read(running, administration + ".operations.edges"))
          .isEmpty();
      assertThat(JsonPath.<String>read(stopping, administration + ".status")).isEqualTo("STOPPING");
      assertThat(JsonPath.<String>read(stopping, administration + ".currentOperation.id"))
          .isEqualTo(firstScan);
      assertThat(JsonPath.<Object>read(idle, administration + ".currentOperation")).isNull();
      assertThat(
              JsonPath.<List<Map<String, Object>>>read(
                  idle, administration + ".operations.edges[*].node"))
          .singleElement()
          .satisfies(ended -> {
            assertThat(ended)
                .containsEntry("id", firstScan)
                .containsEntry("requestedBy", requester)
                .containsEntry(
                    "startedOn",
                    JsonPath.read(running, administration + ".currentOperation.startedOn"))
                .containsEntry("conclusion", "STOPPED");
            assertThat(ended.get("endedOn")).isNotNull();
          });
      assertThat(secondScan).isNotEqualTo(firstScan);
      assertThat(
              JsonPath.<List<String>>read(
                  afterSecond, administration + ".operations.edges[*].node.id"))
          .containsExactly(secondScan, firstScan);
    } finally {
      libraryOperationScheduler.start();
      postGraphQl(removeLibraryMutation(library.getId()), adminToken).andExpect(status().isOk());
    }
  }

  @Test
  @DisplayName("Should name the System actor as the requester of a scan that no user requested")
  void shouldNameTheSystemActorAsTheRequesterOfAScanThatNoUserRequested() throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var adminToken = authTestSupport.profileBearer(identity);
    var library = saveLibraryNamed("Rescanned", libraryDirectory);
    var administration = "$.data.library.administration";
    var scanEnded = scanEndedListener.scanEnded(library.getId());

    try {
      // The stopped scheduler keeps the scan open until the test starts the scheduler.
      libraryOperationScheduler.stop();
      libraryOperationService.startLibraryScanAsSystemActor(library.getId());
      var running = libraryOperations(library.getId(), adminToken);
      libraryOperationScheduler.start();
      scanEnded.get(BOUND_SECONDS, TimeUnit.SECONDS);
      var idle = libraryOperations(library.getId(), adminToken);

      assertThat(JsonPath.<String>read(running, administration + ".currentOperation.requestedBy"))
          .isEqualTo(SystemActor.ID.toString());
      assertThat(
              JsonPath.<List<Map<String, Object>>>read(
                  idle, administration + ".operations.edges[*].node"))
          .singleElement()
          .satisfies(ended ->
              assertThat(ended)
                  .containsEntry("requestedBy", SystemActor.ID.toString())
                  .containsEntry("conclusion", "FINISHED"));
    } finally {
      libraryOperationScheduler.start();
      postGraphQl(removeLibraryMutation(library.getId()), adminToken).andExpect(status().isOk());
    }
  }

  @Test
  @DisplayName(
      "Should show the library's probes and the scan's pending primary artwork while the scan runs"
          + " and stops, and no progress once the library is idle")
  void shouldShowTheProgressOfTheScanWhileItRunsAndStopsAndNoneOnceTheLibraryIsIdle()
      throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var adminToken = authTestSupport.profileBearer(identity);
    var library = saveLibraryNamed("Progress", libraryDirectory);
    var movie =
        movieRepository.saveAndFlush(Movie.builder().title("Progress").library(library).build());
    var saved = mediaFileWithRequestedProbe(library);
    assertThat(
            probeOutcomes.publish(
                ProbePublication.builder()
                    .mediaFileId(saved.getId())
                    .snapshot(PROBE_INPUTS.snapshot())
                    .probeVersion(PROBE_INPUTS.probeVersion())
                    .outcome(new ProbeOutcome.Failure(ProbeError.INVALID_MEDIA))
                    .build()))
        .isTrue();
    var failed = mediaFileWithRequestedProbe(library);
    assertThat(
            probeOutcomes.trySaveProbeFailure(
                failed.getId(),
                PROBE_INPUTS,
                ProbeAttemptFailure.builder()
                    .reason(ItemFailureReason.SOURCE_INACCESSIBLE)
                    .detail("Worker could not read the source")
                    .failedAt(Instant.parse("2026-12-01T13:00:00Z"))
                    .build()))
        .isTrue();
    mediaFileWithRequestedProbe(library);
    var administration = "$.data.library.administration";
    var scanEnded = scanEndedListener.scanEnded(library.getId());

    try {
      // The stopped scheduler keeps the scan open until the test starts the scheduler.
      libraryOperationScheduler.stop();
      postGraphQl(startLibraryScanMutation(library.getId()), adminToken);
      var scanId =
          UUID.fromString(
              JsonPath.read(
                  libraryOperationProgress(library.getId(), adminToken),
                  administration + ".currentOperation.id"));
      var artworkGeneration = requestPosterAndBackdrop(movie, scanId);
      var running = libraryOperationProgress(library.getId(), adminToken);
      postGraphQl(stopLibraryMutation("stopLibraryScan", library.getId()), adminToken);
      var stopping = libraryOperationProgress(library.getId(), adminToken);
      // A stopped scan still waits for its primary artwork, which nothing fetches in this test.
      transactionTemplate.executeWithoutResult(_ ->
          artworkRequests.tryCompleteGeneration(
              new ArtworkTarget(movie.getId(), ImageEntityType.MOVIE), artworkGeneration));
      libraryOperationScheduler.start();
      scanEnded.get(BOUND_SECONDS, TimeUnit.SECONDS);
      var idle = libraryOperationProgress(library.getId(), adminToken);

      var progress =
          Map.of(
              "probes", Map.of("saved", 1, "failed", 1, "pending", 1), "primaryImagesPending", 2);
      assertThat(JsonPath.<Object>read(running, administration + ".currentOperation.progress"))
          .isEqualTo(progress);
      assertThat(JsonPath.<String>read(stopping, administration + ".status")).isEqualTo("STOPPING");
      assertThat(JsonPath.<Object>read(stopping, administration + ".currentOperation.progress"))
          .isEqualTo(progress);
      assertThat(JsonPath.<Object>read(idle, administration + ".currentOperation")).isNull();
      assertThat(JsonPath.<String>read(idle, administration + ".operations.edges[0].node.id"))
          .isEqualTo(scanId.toString());
      assertThat(JsonPath.<Object>read(idle, administration + ".operations.edges[0].node.progress"))
          .isNull();
    } finally {
      libraryOperationScheduler.start();
      postGraphQl(removeLibraryMutation(library.getId()), adminToken).andExpect(status().isOk());
    }
  }

  private MediaFile mediaFileWithRequestedProbe(Library library) {
    var file =
        mediaFileRepository.saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.MATCHED)
                .filename("progress.mkv")
                .filepathUri(
                    FilepathCodec.encode(libraryDirectory.resolve(UUID.randomUUID() + ".mkv")))
                .size(PROBE_INPUTS.snapshot().size())
                .build());
    assertThat(probeOutcomes.trySaveProbeRequest(file.getId(), PROBE_INPUTS)).isTrue();
    return file;
  }

  private long requestPosterAndBackdrop(Movie movie, UUID libraryOperationId) {
    var artwork =
        ArtworkSources.builder()
            .targetId(movie.getId())
            .targetType(ImageEntityType.MOVIE)
            .sources(
                List.of(
                    new TmdbImageSource(ImageType.POSTER, "/poster.jpg"),
                    new TmdbImageSource(ImageType.BACKDROP, "/backdrop.jpg")))
            .build();
    SavedArtworkRequest saved =
        transactionTemplate.execute(_ ->
            artworkRequests.saveRequest(
                NewArtworkRequest.builder()
                    .artwork(artwork)
                    .refreshMode(ImageRefreshMode.PRESERVE)
                    .requestedAt(Instant.now())
                    .libraryOperationId(Optional.of(libraryOperationId))
                    .build()));
    assertThat(saved).isNotNull();
    return saved.generation();
  }

  private String libraryOperationProgress(UUID libraryId, String token) throws Exception {
    var progress = "progress { probes { saved failed pending } primaryImagesPending }";
    var query =
        ("query { library(id: \\\"%s\\\") { administration { status currentOperation { id %s }"
                + " operations { edges { node { id %s } } } } } }")
            .formatted(libraryId, progress, progress);
    return postGraphQl(query, token)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  private String libraryOperations(UUID libraryId, String token) throws Exception {
    var query =
        ("query { library(id: \\\"%s\\\") { administration { status currentOperation { id kind"
                + " requestedBy startedOn endedOn conclusion } operations { edges { node { id kind"
                + " requestedBy startedOn endedOn conclusion } } } } } }")
            .formatted(libraryId);
    return postGraphQl(query, token)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  @Test
  @DisplayName(
      "Should return the library without its administration and with FORBIDDEN when the Profile is"
          + " not a ServerAdmin")
  void shouldReturnLibraryWithoutAdministrationAndWithForbiddenWhenProfileIsNotServerAdmin()
      throws Exception {
    identity = authTestSupport.createIdentity();

    assertAdministrationRefused(authTestSupport.profileBearer(identity));
  }

  @Test
  @DisplayName(
      "Should return the library without its administration and with FORBIDDEN when the"
          + " ServerAdmin's session is device-bound")
  void
      shouldReturnLibraryWithoutAdministrationAndWithForbiddenWhenServerAdminsSessionIsDeviceBound()
          throws Exception {
    identity = authTestSupport.createAdminIdentity();

    assertAdministrationRefused(authTestSupport.deviceBoundProfileBearer(identity));
  }

  @Test
  @DisplayName("Should preserve library when remove is denied")
  void shouldPreserveLibraryWhenRemoveDeniedForUserRole() throws Exception {
    identity = authTestSupport.createIdentity();
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());

    try {
      postGraphQl(removeLibraryMutation(library.getId()), authTestSupport.profileBearer(identity))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors[0].extensions.code").value("FORBIDDEN"));

      assertThat(libraryRepository.existsById(library.getId())).isTrue();
    } finally {
      libraryRepository.deleteById(library.getId());
    }
  }

  @Test
  @DisplayName("Should remove library when the Account is a ServerAdmin")
  void shouldRemoveLibraryWhenAccountIsServerAdmin() throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());

    postGraphQl(removeLibraryMutation(library.getId()), authTestSupport.profileBearer(identity))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.removeLibrary.removedLibraryId").value(library.getId().toString()));

    assertThat(libraryRepository.existsById(library.getId())).isFalse();
  }

  @Test
  @DisplayName(
      "Should show STOPPING, refuse other library work and return the library HEALTHY when a"
          + " ServerAdmin stops a stored scan")
  void shouldShowStoppingRefuseOtherLibraryWorkAndReturnTheLibraryHealthyWhenAScanIsStopped()
      throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var adminToken = authTestSupport.profileBearer(identity);
    var library =
        libraryRepository.saveAndFlush(
            LibraryFixtureCreator.unsavedLibraryBuilder()
                .name("Stopped Library")
                .filepathUri(FilepathCodec.encode(libraryDirectory))
                .status(LibraryStatus.HEALTHY)
                .build());
    var scanEnded = scanEndedListener.scanEnded(library.getId());

    // The stopped scheduler keeps the stopped scan stored and the library STOPPING.
    libraryOperationScheduler.stop();
    try {
      postGraphQl(startLibraryScanMutation(library.getId()), adminToken)
          .andExpect(
              jsonPath("$.data.startLibraryScan.library.administration.status").value("SCANNING"));

      for (var attempt = 0; attempt < 2; attempt++) {
        postGraphQl(stopLibraryMutation("stopLibraryScan", library.getId()), adminToken)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(
                jsonPath("$.data.stopLibraryScan.library.administration.status").value("STOPPING"))
            .andExpect(jsonPath("$.data.stopLibraryScan.userErrors").isEmpty());
      }

      postGraphQl(startLibraryRefreshMutation(library.getId()), adminToken)
          .andExpect(jsonPath("$.data.startLibraryRefresh.library").doesNotExist())
          .andExpect(
              jsonPath("$.data.startLibraryRefresh.userErrors[0].message")
                  .value("A library scan is stopping."))
          .andExpect(jsonPath("$.data.startLibraryRefresh.userErrors[0].status").value("STOPPING"));
      postGraphQl(stopLibraryMutation("stopLibraryRefresh", library.getId()), adminToken)
          .andExpect(jsonPath("$.data.stopLibraryRefresh.library").doesNotExist())
          .andExpect(
              jsonPath("$.data.stopLibraryRefresh.userErrors[0].__typename")
                  .value("LibraryRefreshNotInProgressError"))
          .andExpect(
              jsonPath("$.data.stopLibraryRefresh.userErrors[0].message")
                  .value(
                      "No library refresh is in progress, so there is nothing to stop. A library"
                          + " scan is stopping."))
          .andExpect(jsonPath("$.data.stopLibraryRefresh.userErrors[0].status").value("STOPPING"));
    } finally {
      libraryOperationScheduler.start();
    }

    try {
      scanEnded.get(BOUND_SECONDS, TimeUnit.SECONDS);
      assertThat(libraryRepository.findById(library.getId()).orElseThrow().getStatus())
          .isEqualTo(LibraryStatus.HEALTHY);
      assertThat(libraryOperationsOf(library.getId())).isZero();
    } finally {
      postGraphQl(removeLibraryMutation(library.getId()), adminToken).andExpect(status().isOk());
    }
  }

  @Test
  @DisplayName(
      "Should return LibraryBusyError with the library's status when startLibraryRefresh meets a"
          + " running scan")
  void shouldReturnLibraryBusyErrorWithLibraryStatusWhenStartLibraryRefreshMeetsRunningScan()
      throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var adminToken = authTestSupport.profileBearer(identity);
    var library =
        libraryRepository.saveAndFlush(
            LibraryFixtureCreator.unsavedLibraryBuilder()
                .name("Busy Library")
                .filepathUri(FilepathCodec.encode(libraryDirectory))
                .status(LibraryStatus.HEALTHY)
                .build());
    var scanEnded = scanEndedListener.scanEnded(library.getId());

    // The stopped scheduler keeps the scan stored and the library SCANNING.
    libraryOperationScheduler.stop();
    try {
      postGraphQl(startLibraryScanMutation(library.getId()), adminToken)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors").doesNotExist())
          .andExpect(
              jsonPath("$.data.startLibraryScan.library.administration.status").value("SCANNING"))
          .andExpect(jsonPath("$.data.startLibraryScan.userErrors").isEmpty());

      postGraphQl(startLibraryRefreshMutation(library.getId()), adminToken)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors").doesNotExist())
          .andExpect(jsonPath("$.data.startLibraryRefresh.library").doesNotExist())
          .andExpect(
              jsonPath("$.data.startLibraryRefresh.userErrors[0].__typename")
                  .value("LibraryBusyError"))
          .andExpect(
              jsonPath("$.data.startLibraryRefresh.userErrors[0].message")
                  .value("A library scan is already in progress."))
          .andExpect(jsonPath("$.data.startLibraryRefresh.userErrors[0].status").value("SCANNING"));
    } finally {
      libraryOperationScheduler.start();
    }

    try {
      scanEnded.get(BOUND_SECONDS, TimeUnit.SECONDS);
    } finally {
      postGraphQl(removeLibraryMutation(library.getId()), adminToken).andExpect(status().isOk());
    }
  }

  @Test
  @DisplayName("Should return the library's audit timestamps when a ServerAdmin starts a scan")
  void shouldReturnLibrarysAuditTimestampsWhenServerAdminStartsScan() throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var adminToken = authTestSupport.profileBearer(identity);
    var library =
        libraryRepository.saveAndFlush(
            LibraryFixtureCreator.unsavedLibraryBuilder()
                .name("Audited Library")
                .filepathUri(FilepathCodec.encode(libraryDirectory))
                .status(LibraryStatus.HEALTHY)
                .build());
    var scanEnded = scanEndedListener.scanEnded(library.getId());

    // The stopped scheduler keeps the library's row as the scan's start left it.
    libraryOperationScheduler.stop();
    try {
      var response =
          postGraphQl(startLibraryScanWithAuditTimestampsMutation(library.getId()), adminToken);

      var returned = auditTimestampsOf(response, "$.data.startLibraryScan.library.administration");
      var stored = libraryRepository.findById(library.getId()).orElseThrow();
      assertThat(returned.createdOn()).isEqualTo(stored.getCreatedOn());
      assertThat(returned.lastModifiedOn()).isEqualTo(stored.getLastModifiedOn());
    } finally {
      libraryOperationScheduler.start();
    }

    try {
      scanEnded.get(BOUND_SECONDS, TimeUnit.SECONDS);
    } finally {
      postGraphQl(removeLibraryMutation(library.getId()), adminToken).andExpect(status().isOk());
    }
  }

  @Test
  @DisplayName(
      "Should return the added library's audit timestamps when a ServerAdmin adds a library")
  void shouldReturnAddedLibrarysAuditTimestampsWhenServerAdminAddsLibrary() throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var adminToken = authTestSupport.profileBearer(identity);

    // The stopped scheduler keeps the library's row as the first scan's start left it.
    libraryOperationScheduler.stop();
    UUID libraryId;
    try {
      var content =
          postGraphQl(addLibraryWithAuditTimestampsMutation(libraryDirectory), adminToken)
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.errors").doesNotExist())
              .andExpect(
                  jsonPath("$.data.addLibrary.library.administration.status").value("SCANNING"))
              .andReturn()
              .getResponse()
              .getContentAsString();
      libraryId = UUID.fromString(JsonPath.read(content, "$.data.addLibrary.library.id"));

      var returned = auditTimestampsOf(content, "$.data.addLibrary.library.administration");
      var stored = libraryRepository.findById(libraryId).orElseThrow();
      assertThat(returned.createdOn()).isEqualTo(stored.getCreatedOn());
      assertThat(returned.lastModifiedOn()).isEqualTo(stored.getLastModifiedOn());
    } finally {
      libraryOperationScheduler.start();
    }

    try {
      scanEndedListener.scanEnded(libraryId).get(BOUND_SECONDS, TimeUnit.SECONDS);
    } finally {
      postGraphQl(removeLibraryMutation(libraryId), adminToken).andExpect(status().isOk());
    }
  }

  @ParameterizedTest
  @CsvSource({"movies/action, INSIDE", "'', CONTAINS"})
  @DisplayName(
      "Should refuse addLibrary with LibraryPathOverlapError naming the library when the path"
          + " overlaps another library's path")
  void shouldRefuseAddLibraryWithLibraryPathOverlapErrorWhenPathOverlapsAnotherLibrarysPath(
      String addedFolder, String relation) throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var registeredFolder = Files.createDirectories(libraryDirectory.resolve("movies"));
    var registered = saveLibraryNamed("Movies", registeredFolder);
    var added = Files.createDirectories(libraryDirectory.resolve(addedFolder));

    try {
      postGraphQl(addLibraryWithUserErrorsMutation(added), authTestSupport.profileBearer(identity))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors").doesNotExist())
          .andExpect(jsonPath("$.data.addLibrary.library").doesNotExist())
          .andExpect(
              jsonPath("$.data.addLibrary.userErrors[0].__typename")
                  .value("LibraryPathOverlapError"))
          .andExpect(jsonPath("$.data.addLibrary.userErrors[0].relation").value(relation))
          .andExpect(jsonPath("$.data.addLibrary.userErrors[0].inputPath[0]").value("filepath"))
          .andExpect(
              jsonPath("$.data.addLibrary.userErrors[0].conflictingLibrary.id")
                  .value(registered.getId().toString()))
          .andExpect(
              jsonPath("$.data.addLibrary.userErrors[0].conflictingPath")
                  .value(registeredFolder.toAbsolutePath().normalize().toString()));

      assertThat(librariesAt(added)).isEmpty();
    } finally {
      libraryRepository.deleteById(registered.getId());
    }
  }

  @Test
  @DisplayName(
      "Should refuse addLibrary with LibraryPathAlreadyRegisteredError naming the library when"
          + " another library uses the path")
  void shouldRefuseAddLibraryWithLibraryPathAlreadyRegisteredErrorWhenAnotherLibraryUsesPath()
      throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var registered = saveLibraryNamed("Audiobooks", libraryDirectory);

    try {
      postGraphQl(
              addLibraryWithUserErrorsMutation(libraryDirectory),
              authTestSupport.profileBearer(identity))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors").doesNotExist())
          .andExpect(jsonPath("$.data.addLibrary.library").doesNotExist())
          .andExpect(
              jsonPath("$.data.addLibrary.userErrors[0].__typename")
                  .value("LibraryPathAlreadyRegisteredError"))
          .andExpect(jsonPath("$.data.addLibrary.userErrors[0].inputPath[0]").value("filepath"))
          .andExpect(
              jsonPath("$.data.addLibrary.userErrors[0].conflictingLibrary.id")
                  .value(registered.getId().toString()))
          .andExpect(
              jsonPath("$.data.addLibrary.userErrors[0].conflictingLibrary.name")
                  .value("Audiobooks"))
          .andExpect(
              jsonPath("$.data.addLibrary.userErrors[0].conflictingPath")
                  .value(libraryDirectory.toAbsolutePath().normalize().toString()));

      assertThat(librariesAt(libraryDirectory)).containsExactly(registered.getId());
    } finally {
      libraryRepository.deleteById(registered.getId());
    }
  }

  @Test
  @DisplayName(
      "Should deny library administration when the token claims admin but the live row does not")
  void shouldDenyLibraryAdministrationWhenTokenClaimsAdminButLiveRowDoesNot() throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var adminToken = authTestSupport.profileBearer(identity);
    demoteToUser(identity);
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());

    try {
      postGraphQl(removeLibraryMutation(library.getId()), adminToken)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors[0].extensions.code").value("FORBIDDEN"));

      assertThat(libraryRepository.existsById(library.getId())).isTrue();
    } finally {
      libraryRepository.deleteById(library.getId());
    }
  }

  @Test
  @DisplayName(
      "Should allow library administration when the token claims user but the live row is admin")
  void shouldAllowLibraryAdministrationWhenTokenClaimsUserButLiveRowIsAdmin() throws Exception {
    identity = authTestSupport.createIdentity();
    var userToken = authTestSupport.profileBearer(identity);
    promoteToAdmin(identity);
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());

    postGraphQl(removeLibraryMutation(library.getId()), userToken)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.removeLibrary.removedLibraryId").value(library.getId().toString()));

    assertThat(libraryRepository.existsById(library.getId())).isFalse();
  }

  @Test
  @DisplayName("Should deny library administration when the live ServerAdmin is disabled")
  void shouldDenyLibraryAdministrationWhenLiveServerAdminIsDisabled() throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var adminToken = authTestSupport.profileBearer(identity);
    disable(identity);
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());

    try {
      postGraphQl(removeLibraryMutation(library.getId()), adminToken)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors[0].extensions.code").value("FORBIDDEN"));

      assertThat(libraryRepository.existsById(library.getId())).isTrue();
    } finally {
      libraryRepository.deleteById(library.getId());
    }
  }

  @Test
  @DisplayName("Should finish authorized removal when ServerAdmin revocation runs concurrently")
  void shouldFinishAuthorizedRemovalWhenServerAdminRevocationRunsConcurrently() throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var adminToken = authTestSupport.profileBearer(identity);
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var removalGate = blockingLibraryRemovalListener.holdBeforeCommit();
    var lockProbe = new PostgresLockProbe(entityManager, jdbcTemplate);

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      try {
        var removal =
            executor.submit(() ->
                postGraphQl(removeLibraryMutation(library.getId()), adminToken)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.errors").doesNotExist())
                    .andExpect(
                        jsonPath("$.data.removeLibrary.removedLibraryId")
                            .value(library.getId().toString())));
        assertThat(removalGate.reached().await(BOUND_SECONDS, TimeUnit.SECONDS)).isTrue();

        var revocationTransactionStarted = new CountDownLatch(1);
        var revocationBackendPid = new AtomicInteger();
        var revocation =
            executor.submit(() -> {
              demoteToUser(identity, revocationTransactionStarted, revocationBackendPid, lockProbe);
              return null;
            });
        assertThat(revocationTransactionStarted.await(BOUND_SECONDS, TimeUnit.SECONDS)).isTrue();

        await()
            .atMost(Duration.ofSeconds(BOUND_SECONDS))
            .untilAsserted(() ->
                assertThat(lockProbe.isUserAccountUpdateWaiting(revocationBackendPid.get()))
                    .isTrue());

        blockingLibraryRemovalListener.release();
        removal.get(BOUND_SECONDS, TimeUnit.SECONDS);
        revocation.get(BOUND_SECONDS, TimeUnit.SECONDS);
      } finally {
        blockingLibraryRemovalListener.release();
      }
    }

    assertThat(libraryRepository.existsById(library.getId())).isFalse();
    assertThat(userAccountRepository.findById(identity.account().getId()).orElseThrow())
        .extracting(UserAccount::isServerAdmin)
        .isEqualTo(false);
  }

  @Test
  @DisplayName(
      "Should name the ServerAdmin as creator and the System actor as modifier when a ServerAdmin"
          + " adds a library")
  void shouldNameServerAdminAsCreatorAndSystemActorAsModifierWhenServerAdminAddsLibrary()
      throws Exception {
    identity = authTestSupport.createAdminIdentity();
    var adminToken = authTestSupport.profileBearer(identity);

    var response =
        postGraphQl(addLibraryMutation(libraryDirectory), adminToken)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andReturn();
    var libraryId =
        UUID.fromString(
            JsonPath.read(
                response.getResponse().getContentAsString(), "$.data.addLibrary.library.id"));

    try {
      scanEndedListener.scanEnded(libraryId).get(BOUND_SECONDS, TimeUnit.SECONDS);

      var library = libraryRepository.findById(libraryId).orElseThrow();
      assertThat(library.getCreatedBy()).isEqualTo(identity.account().getId());
      assertThat(library.getLastModifiedBy()).isEqualTo(SystemActor.ID);
    } finally {
      postGraphQl(removeLibraryMutation(libraryId), adminToken).andExpect(status().isOk());
    }
  }

  private void assertAdministrationRefused(String bearer) throws Exception {
    var library = saveLibraryNamed("Shared", libraryDirectory);

    try {
      postGraphQl(libraryAdministrationQuery(library.getId()), bearer)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.library.name").value("Shared"))
          .andExpect(jsonPath("$.data.library.administration").value(nullValue()))
          .andExpect(jsonPath("$.errors.length()").value(1))
          .andExpect(jsonPath("$.errors[0].extensions.code").value("FORBIDDEN"))
          .andExpect(jsonPath("$.errors[0].path[0]").value("library"))
          .andExpect(jsonPath("$.errors[0].path[1]").value("administration"));
    } finally {
      libraryRepository.deleteById(library.getId());
    }
  }

  private static String libraryAdministrationQuery(UUID libraryId) {
    return ("query { library(id: \\\"%s\\\") { name administration { filepathUri status"
            + " scanStartedOn scanCompletedOn createdBy createdOn lastModifiedBy lastModifiedOn"
            + " currentOperation { id } operations { edges { node { id } } pageInfo { hasNextPage"
            + " } } } } }")
        .formatted(libraryId);
  }

  private Library saveLibraryNamed(String name, Path directory) {
    return libraryRepository.saveAndFlush(
        LibraryFixtureCreator.unsavedLibraryBuilder()
            .name(name)
            .filepathUri(FilepathCodec.encode(directory))
            .status(LibraryStatus.HEALTHY)
            .build());
  }

  private List<UUID> librariesAt(Path directory) {
    return jdbcTemplate.queryForList(
        "SELECT id FROM library WHERE filepath_uri = ?",
        UUID.class,
        FilepathCodec.encode(directory));
  }

  private int libraryOperationsOf(UUID libraryId) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM library_operation WHERE library_id = ? AND ended_at IS NULL",
        Integer.class,
        libraryId);
  }

  private void demoteToUser(AuthTestSupport.TestIdentity identity) {
    var account = userAccountRepository.findById(identity.account().getId()).orElseThrow();
    account.setServerAdmin(false);
    userAccountRepository.saveAndFlush(account);
  }

  private void demoteToUser(
      AuthTestSupport.TestIdentity identity,
      CountDownLatch transactionStarted,
      AtomicInteger backendPid,
      PostgresLockProbe lockProbe) {
    transactionTemplate.executeWithoutResult(_ -> {
      var account = userAccountRepository.findById(identity.account().getId()).orElseThrow();
      backendPid.set(lockProbe.currentBackendPid());
      transactionStarted.countDown();
      account.setServerAdmin(false);
      userAccountRepository.saveAndFlush(account);
    });
  }

  private void promoteToAdmin(AuthTestSupport.TestIdentity identity) {
    var account = userAccountRepository.findById(identity.account().getId()).orElseThrow();
    account.setServerAdmin(true);
    userAccountRepository.saveAndFlush(account);
  }

  private void disable(AuthTestSupport.TestIdentity identity) {
    var account = userAccountRepository.findById(identity.account().getId()).orElseThrow();
    account.setEnabled(false);
    userAccountRepository.saveAndFlush(account);
  }

  private static String addLibraryMutation(Path directory) {
    return ("mutation { addLibrary(input: {name: \\\"Added\\\", filepath: \\\"%s\\\","
            + " type: MOVIE, backend: LOCAL}) { library { id } } }")
        .formatted(directory.toAbsolutePath());
  }

  private static String addLibraryWithUserErrorsMutation(Path directory) {
    return ("mutation { addLibrary(input: {name: \\\"Added\\\", filepath: \\\"%s\\\","
            + " type: MOVIE, backend: LOCAL}) { library { id } userErrors { __typename"
            + " ... on InputMutationError { inputPath }"
            + " ... on LibraryPathAlreadyRegisteredError { conflictingLibrary { id name }"
            + " conflictingPath }"
            + " ... on LibraryPathOverlapError { relation conflictingLibrary { id name }"
            + " conflictingPath } } } }")
        .formatted(directory.toAbsolutePath());
  }

  private static String addLibraryWithAuditTimestampsMutation(Path directory) {
    return ("mutation { addLibrary(input: {name: \\\"Audited\\\", filepath: \\\"%s\\\","
            + " type: MOVIE, backend: LOCAL}) { library { id administration { status"
            + " createdOn lastModifiedOn } } } }")
        .formatted(directory.toAbsolutePath());
  }

  private static String startLibraryScanWithAuditTimestampsMutation(UUID libraryId) {
    return ("mutation { startLibraryScan(input: {libraryId: \\\"%s\\\"}) { library {"
            + " administration { createdOn lastModifiedOn } } } }")
        .formatted(libraryId);
  }

  private static AuditTimestamps auditTimestampsOf(ResultActions response, String libraryPath)
      throws Exception {
    var content =
        response
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return auditTimestampsOf(content, libraryPath);
  }

  private static AuditTimestamps auditTimestampsOf(String content, String libraryPath) {
    return new AuditTimestamps(
        Instant.parse(JsonPath.read(content, libraryPath + ".createdOn")),
        Instant.parse(JsonPath.read(content, libraryPath + ".lastModifiedOn")));
  }

  private record AuditTimestamps(Instant createdOn, Instant lastModifiedOn) {}

  private static String startLibraryScanMutation(UUID libraryId) {
    return ("mutation { startLibraryScan(input: {libraryId: \\\"%s\\\"}) { library {"
            + " administration { status } } userErrors { __typename } } }")
        .formatted(libraryId);
  }

  private static String stopLibraryMutation(String mutationName, UUID libraryId) {
    var notInProgressError = "LibraryScanNotInProgressError";
    if (mutationName.equals("stopLibraryRefresh")) {
      notInProgressError = "LibraryRefreshNotInProgressError";
    }

    return ("mutation { %s(input: {libraryId: \\\"%s\\\"}) { library { administration { status } }"
            + " userErrors { __typename ... on MutationError { message } ... on %s { status } } } }")
        .formatted(mutationName, libraryId, notInProgressError);
  }

  private static String startLibraryRefreshMutation(UUID libraryId) {
    return ("mutation { startLibraryRefresh(input: {libraryId: \\\"%s\\\"}) { library {"
            + " administration { status } } userErrors { __typename ... on MutationError { message }"
            + " ... on LibraryBusyError { status } } } }")
        .formatted(libraryId);
  }

  private String removeLibraryMutation(UUID libraryId) {
    return ("mutation { removeLibrary(input: {libraryId: \\\"%s\\\"}) { removedLibraryId"
            + " userErrors { __typename } } }")
        .formatted(libraryId);
  }

  private ResultActions postGraphQl(String query, String token) throws Exception {
    return mockMvc.perform(
        post("/graphql")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"query\": \"%s\"}".formatted(query))
            .with(bearer(token)));
  }
}
