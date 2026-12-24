package com.streamarr.server.services.library;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.defaultIdentityBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryOperation;
import com.streamarr.server.domain.LibraryOperationConclusion;
import com.streamarr.server.domain.LibraryOperationEnd;
import com.streamarr.server.domain.LibraryOperationKind;
import com.streamarr.server.domain.LibraryOperationProgress;
import com.streamarr.server.domain.LibraryOperationRejection;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.SkippedFile;
import com.streamarr.server.domain.SkippedFileReason;
import com.streamarr.server.domain.media.ArtworkSources;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.ImageSource.TmdbImageSource;
import com.streamarr.server.domain.media.ImageType;
import com.streamarr.server.domain.media.NewArtworkRequest;
import com.streamarr.server.domain.pagination.PaginationDirection;
import com.streamarr.server.domain.task.LibraryProbeCounts;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeArtworkRequestRepository;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeItemResultRepository;
import com.streamarr.server.fakes.FakeLibraryMutationTransaction;
import com.streamarr.server.fakes.FakeLibraryOperationRepository;
import com.streamarr.server.fakes.FakeLibraryOperationScheduling;
import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeSkippedFileRepository;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.mutation.ConstraintViolationTranslator;
import com.streamarr.server.services.mutation.MutationTransactions;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.pagination.PageRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

@Tag("UnitTest")
@DisplayName("Library Administration Service Tests")
class LibraryAdministrationServiceTest {

  private final AuthenticatedIdentity identity = defaultIdentityBuilder().build();
  private final FakeAuthorizationService authorizationService =
      new FakeAuthorizationService(identity);
  private final RecordingLibraryManagementService libraryManagementService =
      new RecordingLibraryManagementService();
  private final FakeLibraryRepository libraries = new FakeLibraryRepository();
  private final FakeLibraryOperationRepository libraryOperations =
      new FakeLibraryOperationRepository(libraries);
  private final FakeLibraryMutationTransaction libraryMutationTransaction =
      new FakeLibraryMutationTransaction();
  private final LibraryOperationService libraryOperationService =
      LibraryOperationService.builder()
          .libraryOperations(libraryOperations)
          .scheduling(new FakeLibraryOperationScheduling())
          .mutationTransactions(
              new MutationTransactions(
                  new FakeTransactionManager(), new ConstraintViolationTranslator()))
          .libraryMutationTransaction(libraryMutationTransaction)
          .eventPublisher(new CapturingEventPublisher())
          .metrics(new LibraryOperationMetrics(new SimpleMeterRegistry()))
          .build();
  private final FakeSkippedFileRepository skippedFiles = new FakeSkippedFileRepository();
  private final Map<UUID, LibraryProbeCounts> probeCountsByLibrary = new HashMap<>();
  private Runnable whileCountingProbes = () -> {};
  private final FakeArtworkRequestRepository artworkRequests =
      new FakeArtworkRequestRepository(new FakeItemResultRepository());
  private final LibraryAdministrationService libraryAdministrationService =
      new LibraryAdministrationService(
          authorizationService,
          libraryManagementService,
          libraryOperationService,
          new LibrarySkippedFilesList(skippedFiles),
          new UnlistedEpisodeFilesList(new FakeMediaFileRepository()),
          libraryOperations,
          libraryId -> {
            whileCountingProbes.run();
            return probeCountsByLibrary.getOrDefault(
                libraryId, LibraryProbeCounts.builder().build());
          },
          artworkRequests);

  @Test
  @DisplayName("Should authorize and add a Library through the application service")
  void shouldAuthorizeAndAddLibraryThroughApplicationService() {
    var library = Library.builder().name("Movies").build();

    var outcome = libraryAdministrationService.addLibrary(identity, library);

    assertThat(outcome).isEqualTo(Outcome.accepted(library));
    assertThat(authorizationService.recordedIntents()).containsExactly(new Intent.AddLibrary());
    assertThat(libraryManagementService.addedIdentity()).contains(identity);
    assertThat(libraryManagementService.addedLibrary()).contains(library);
  }

  @Test
  @DisplayName("Should reject removal before mutating a Library when authorization denies")
  void shouldRejectRemovalBeforeMutatingLibraryWhenAuthorizationDenies() {
    var libraryId = UUID.randomUUID();
    authorizationService.denyAll();

    assertThatThrownBy(() -> libraryAdministrationService.removeLibrary(identity, libraryId))
        .isInstanceOf(AccessDeniedException.class);

    assertThat(libraryManagementService.removedLibraryId()).isEmpty();
  }

  @Test
  @DisplayName("Should authorize and remove a Library through the application service")
  void shouldAuthorizeAndRemoveLibraryThroughApplicationService() {
    var libraryId = UUID.randomUUID();

    var outcome = libraryAdministrationService.removeLibrary(identity, libraryId);

    assertThat(outcome).isEqualTo(Outcome.accepted(libraryId));
    assertThat(authorizationService.recordedIntents())
        .containsExactly(new Intent.RemoveLibrary(libraryId));
    assertThat(libraryManagementService.removedLibraryId()).contains(libraryId);
  }

  @Test
  @DisplayName("Should authorize and start a Library scan through the application service")
  void shouldAuthorizeAndStartLibraryScanThroughApplicationService() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();

    var outcome = libraryAdministrationService.startLibraryScan(identity, libraryId);

    assertThat(outcome.map(Library::getStatus)).isEqualTo(Outcome.accepted(LibraryStatus.SCANNING));
    assertThat(authorizationService.recordedIntents())
        .containsExactly(new Intent.ScanLibrary(libraryId));
    assertThat(libraryMutationTransaction.executions())
        .extracting(FakeLibraryMutationTransaction.Execution::intent)
        .containsExactly(new Intent.ScanLibrary(libraryId));
    assertThat(libraryOperations.libraryOperations())
        .extracting(LibraryOperation::libraryId, LibraryOperation::kind)
        .containsExactly(tuple(libraryId, LibraryOperationKind.SCAN));
  }

  @Test
  @DisplayName("Should refuse a Library scan before storing it when authorization denies")
  void shouldRefuseALibraryScanBeforeStoringItWhenAuthorizationDenies() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();
    authorizationService.denyAll();

    assertThatThrownBy(() -> libraryAdministrationService.startLibraryScan(identity, libraryId))
        .isInstanceOf(AccessDeniedException.class);

    assertThat(libraryOperations.libraryOperations()).isEmpty();
  }

  @Test
  @DisplayName("Should authorize and start a Library refresh through the application service")
  void shouldAuthorizeAndStartLibraryRefreshThroughApplicationService() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();

    var outcome =
        libraryAdministrationService.startLibraryRefresh(
            identity, libraryId, ImageRefreshMode.FORCE_REFRESH);

    assertThat(outcome.map(Library::getStatus))
        .isEqualTo(Outcome.accepted(LibraryStatus.REFRESHING));
    assertThat(authorizationService.recordedIntents())
        .containsExactly(new Intent.RefreshLibrary(libraryId));
    assertThat(libraryOperations.libraryOperations())
        .extracting(LibraryOperation::kind, LibraryOperation::imageRefreshMode)
        .containsExactly(
            tuple(LibraryOperationKind.REFRESH, Optional.of(ImageRefreshMode.FORCE_REFRESH)));
  }

  @Test
  @DisplayName("Should authorize and stop a Library scan through the application service")
  void shouldAuthorizeAndStopLibraryScanThroughApplicationService() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();
    libraryAdministrationService.startLibraryScan(identity, libraryId);

    var outcome = libraryAdministrationService.stopLibraryScan(identity, libraryId);

    assertThat(outcome.map(Library::getStatus)).isEqualTo(Outcome.accepted(LibraryStatus.STOPPING));
    assertThat(authorizationService.recordedIntents())
        .endsWith(new Intent.StopLibraryScan(libraryId));
    assertThat(libraryOperations.operationFor(libraryId).orElseThrow().stopRequested()).isTrue();
  }

  @Test
  @DisplayName("Should authorize and stop a Library refresh through the application service")
  void shouldAuthorizeAndStopLibraryRefreshThroughApplicationService() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();
    libraryAdministrationService.startLibraryRefresh(
        identity, libraryId, ImageRefreshMode.PRESERVE);

    var outcome = libraryAdministrationService.stopLibraryRefresh(identity, libraryId);

    assertThat(outcome.map(Library::getStatus)).isEqualTo(Outcome.accepted(LibraryStatus.STOPPING));
    assertThat(authorizationService.recordedIntents())
        .endsWith(new Intent.StopLibraryRefresh(libraryId));
  }

  @Test
  @DisplayName("Should refuse a stop before storing it when authorization denies")
  void shouldRefuseAStopBeforeStoringItWhenAuthorizationDenies() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();
    libraryAdministrationService.startLibraryScan(identity, libraryId);
    authorizationService.denyAll();

    assertThatThrownBy(() -> libraryAdministrationService.stopLibraryScan(identity, libraryId))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> libraryAdministrationService.stopLibraryRefresh(identity, libraryId))
        .isInstanceOf(AccessDeniedException.class);

    assertThat(libraryOperations.operationFor(libraryId).orElseThrow().stopRequested()).isFalse();
    assertThat(libraries.findById(libraryId).orElseThrow().getStatus())
        .isEqualTo(LibraryStatus.SCANNING);
  }

  @Test
  @DisplayName("Should authorize through the typed intent when library administration is viewed")
  void shouldAuthorizeThroughTypedIntentWhenLibraryAdministrationIsViewed() {
    libraryAdministrationService.requireViewLibraryAdministration(identity);

    assertThat(authorizationService.recordedIntents())
        .containsExactly(new Intent.ViewLibraryAdministration());
  }

  @Test
  @DisplayName("Should refuse viewing library administration when authorization denies")
  void shouldRefuseViewingLibraryAdministrationWhenAuthorizationDenies() {
    authorizationService.denyAll();

    assertThatThrownBy(
            () -> libraryAdministrationService.requireViewLibraryAdministration(identity))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName(
      "Should return the library's skipped files in filepath order when library administration is"
          + " viewed")
  void shouldReturnTheLibrarysSkippedFilesInFilepathOrderWhenLibraryAdministrationIsViewed() {
    var libraryId = UUID.randomUUID();
    var scanId = UUID.randomUUID();
    skippedFiles.trySave(softLink(libraryId, scanId, "file:///library/B%20(2002).mkv"));
    skippedFiles.trySave(softLink(libraryId, scanId, "file:///library/A%20(2001).mkv"));
    skippedFiles.trySave(softLink(UUID.randomUUID(), scanId, "file:///other/C%20(2003).mkv"));

    var page =
        libraryAdministrationService.skippedFiles(
            identity,
            libraryId,
            new PageRequest(Optional.empty(), PaginationDirection.FORWARD, 10));

    assertThat(page.rows())
        .extracting(row -> row.item().filepathUri())
        .containsExactly("file:///library/A%20(2001).mkv", "file:///library/B%20(2002).mkv");
    assertThat(authorizationService.recordedIntents())
        .containsExactly(new Intent.ViewLibraryAdministration());
  }

  @Test
  @DisplayName("Should refuse unlisted episode files when library administration is denied")
  void shouldRefuseUnlistedEpisodeFilesWhenLibraryAdministrationIsDenied() {
    var libraryId = UUID.randomUUID();
    var page =
        PageRequest.builder()
            .position(Optional.empty())
            .direction(PaginationDirection.FORWARD)
            .limit(10)
            .build();
    authorizationService.denyAll();

    assertThatThrownBy(
            () -> libraryAdministrationService.unlistedEpisodeFiles(identity, libraryId, page))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName("Should refuse the library's skipped files when authorization denies")
  void shouldRefuseTheLibrarysSkippedFilesWhenAuthorizationDenies() {
    var libraryId = UUID.randomUUID();
    skippedFiles.trySave(softLink(libraryId, UUID.randomUUID(), "file:///library/A%20(2001).mkv"));
    var firstPage = new PageRequest(Optional.empty(), PaginationDirection.FORWARD, 10);
    authorizationService.denyAll();

    assertThatThrownBy(
            () -> libraryAdministrationService.skippedFiles(identity, libraryId, firstPage))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName(
      "Should return the library's open operation while it stops when library administration is"
          + " viewed")
  void shouldReturnTheLibrarysOpenOperationWhileItStopsWhenLibraryAdministrationIsViewed() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();
    libraryAdministrationService.startLibraryScan(identity, libraryId);
    libraryAdministrationService.stopLibraryScan(identity, libraryId);

    var current = libraryAdministrationService.currentLibraryOperation(identity, libraryId);

    assertThat(current)
        .isEqualTo(libraryOperations.operationFor(libraryId))
        .hasValueSatisfying(operation -> assertThat(operation.stopRequested()).isTrue());
    assertThat(authorizationService.recordedIntents())
        .endsWith(new Intent.ViewLibraryAdministration());
  }

  @Test
  @DisplayName("Should return no operation when the library is idle")
  void shouldReturnNoOperationWhenTheLibraryIsIdle() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();
    endedScan(libraryId);

    assertThat(libraryAdministrationService.currentLibraryOperation(identity, libraryId)).isEmpty();
  }

  @Test
  @DisplayName("Should refuse the library's current operation when authorization denies")
  void shouldRefuseTheLibrarysCurrentOperationWhenAuthorizationDenies() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();
    authorizationService.denyAll();

    assertThatThrownBy(
            () -> libraryAdministrationService.currentLibraryOperation(identity, libraryId))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName(
      "Should return the library's probes and the operation's pending primary artwork when the"
          + " operation is open")
  void shouldReturnTheLibrarysProbesAndTheOperationsPendingPrimaryArtworkWhenTheOperationIsOpen() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();
    libraryAdministrationService.startLibraryScan(identity, libraryId);
    libraryAdministrationService.stopLibraryScan(identity, libraryId);
    var scan = libraryOperations.operationFor(libraryId).orElseThrow();
    var probes = LibraryProbeCounts.builder().saved(3).failed(1).pending(2).build();
    probeCountsByLibrary.put(libraryId, probes);
    probeCountsByLibrary.put(UUID.randomUUID(), LibraryProbeCounts.builder().pending(7).build());
    requestMoviePosterAndBackdrop(scan.id());
    requestMoviePosterAndBackdrop(UUID.randomUUID());

    var progress = libraryAdministrationService.libraryOperationProgress(identity, scan);

    assertThat(progress)
        .contains(
            LibraryOperationProgress.builder().probes(probes).primaryImagesPending(2).build());
    assertThat(authorizationService.recordedIntents())
        .endsWith(new Intent.ViewLibraryAdministration());
  }

  @Test
  @DisplayName(
      "Should return no progress when the operation ends while the server counts its probes")
  void shouldReturnNoProgressWhenTheOperationEndsWhileTheServerCountsItsProbes() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();
    libraryAdministrationService.startLibraryScan(identity, libraryId);
    libraryAdministrationService.stopLibraryScan(identity, libraryId);
    var scan =
        libraryAdministrationService.currentLibraryOperation(identity, libraryId).orElseThrow();
    whileCountingProbes = () -> endStoppedScan(scan);
    probeCountsByLibrary.put(libraryId, LibraryProbeCounts.builder().saved(1).build());

    assertThat(libraryAdministrationService.libraryOperationProgress(identity, scan)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should return no progress when the operation ends and another starts while the server"
          + " counts its probes")
  void shouldReturnNoProgressWhenTheOperationEndsAndAnotherStartsWhileTheServerCountsItsProbes() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();
    libraryAdministrationService.startLibraryScan(identity, libraryId);
    libraryAdministrationService.stopLibraryScan(identity, libraryId);
    var scan =
        libraryAdministrationService.currentLibraryOperation(identity, libraryId).orElseThrow();
    whileCountingProbes =
        () -> {
          endStoppedScan(scan);
          libraryAdministrationService.startLibraryScan(identity, libraryId);
        };
    probeCountsByLibrary.put(libraryId, LibraryProbeCounts.builder().saved(1).build());

    var progress = libraryAdministrationService.libraryOperationProgress(identity, scan);

    assertThat(progress).isEmpty();
    assertThat(libraryOperations.operationFor(libraryId))
        .hasValueSatisfying(next -> assertThat(next.id()).isNotEqualTo(scan.id()));
  }

  @Test
  @DisplayName("Should refuse the operation's progress when authorization denies")
  void shouldRefuseTheOperationsProgressWhenAuthorizationDenies() {
    var libraryId = libraries.save(LibraryFixtureCreator.buildFakeLibrary()).getId();
    libraryAdministrationService.startLibraryScan(identity, libraryId);
    var scan = libraryOperations.operationFor(libraryId).orElseThrow();
    authorizationService.denyAll();

    assertThatThrownBy(() -> libraryAdministrationService.libraryOperationProgress(identity, scan))
        .isInstanceOf(AccessDeniedException.class);
  }

  private void requestMoviePosterAndBackdrop(UUID libraryOperationId) {
    artworkRequests.saveRequest(
        NewArtworkRequest.builder()
            .artwork(
                ArtworkSources.builder()
                    .targetId(UUID.randomUUID())
                    .targetType(ImageEntityType.MOVIE)
                    .sources(
                        List.of(
                            new TmdbImageSource(ImageType.POSTER, "/poster.jpg"),
                            new TmdbImageSource(ImageType.BACKDROP, "/backdrop.jpg")))
                    .build())
            .refreshMode(ImageRefreshMode.PRESERVE)
            .requestedAt(Instant.parse("2026-12-01T10:00:00Z"))
            .libraryOperationId(Optional.of(libraryOperationId))
            .build());
  }

  private void endStoppedScan(LibraryOperation scan) {
    libraryOperations.tryEndLibraryOperation(
        LibraryOperationEnd.builder()
            .libraryOperationId(scan.id())
            .conclusion(LibraryOperationConclusion.STOPPED)
            .endedAt(scan.createdOn().plusSeconds(1))
            .build());
  }

  private void endedScan(UUID libraryId) {
    libraryAdministrationService.startLibraryScan(identity, libraryId);
    libraryOperations.tryEndLibraryOperation(
        LibraryOperationEnd.builder()
            .libraryOperationId(libraryOperations.operationFor(libraryId).orElseThrow().id())
            .conclusion(LibraryOperationConclusion.FINISHED)
            .endedAt(Instant.now())
            .build());
  }

  private static SkippedFile softLink(UUID libraryId, UUID scanId, String filepathUri) {
    return SkippedFile.builder()
        .libraryId(libraryId)
        .libraryOperationId(scanId)
        .filepathUri(filepathUri)
        .reason(SkippedFileReason.SOFT_LINK)
        .build();
  }

  private static final class RecordingLibraryManagementService extends LibraryManagementService {

    private AuthenticatedIdentity addedIdentity;
    private Library addedLibrary;
    private UUID removedLibraryId;

    private RecordingLibraryManagementService() {
      super(null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    @Override
    public Outcome<Library, AddLibraryRejection> addLibrary(
        AuthenticatedIdentity identity, Library library) {
      addedIdentity = identity;
      addedLibrary = library;
      return Outcome.accepted(library);
    }

    @Override
    public Outcome<UUID, LibraryOperationRejection> removeLibrary(
        AuthenticatedIdentity identity, UUID libraryId) {
      removedLibraryId = libraryId;
      return Outcome.accepted(libraryId);
    }

    private Optional<AuthenticatedIdentity> addedIdentity() {
      return Optional.ofNullable(addedIdentity);
    }

    private Optional<Library> addedLibrary() {
      return Optional.ofNullable(addedLibrary);
    }

    private Optional<UUID> removedLibraryId() {
      return Optional.ofNullable(removedLibraryId);
    }
  }
}
