package com.streamarr.server.services.library;

import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.exceptions.LibraryScanFailedException;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.artwork.ArtworkRequestService;
import com.streamarr.server.services.artwork.ArtworkRun;
import com.streamarr.server.services.artwork.ArtworkRunWaiter;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.validation.IgnoredFileValidator;
import com.streamarr.server.services.validation.VideoExtensionValidator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Opens the runs that collect the primary artwork and probes of one scan or file discovery, and
 * waits until a scan's artwork and probes have saved results.
 */
@Service
@Builder
@RequiredArgsConstructor
public class FileDiscoveryRuns {

  private final ArtworkRequestService artworkRequestService;
  private final ArtworkRunWaiter artworkRunWaiter;
  private final ProbeRuns probeRuns;
  private final MediaFileRepository mediaFiles;
  private final IgnoredFileValidator ignoredFiles;
  private final VideoExtensionValidator videoExtensions;

  /** Opens the runs of a file discovery, which waits for nothing. */
  public FileDiscovery open(String operation, Library library) {
    var artworkRun =
        artworkRequestService.openRun(
            operation + " library '" + library.getName() + "'", ImageRefreshMode.PRESERVE);
    return openWith(library, artworkRun);
  }

  /** Opens the runs of a scan, whose artwork requests carry the scan's library operation id. */
  public FileDiscovery openScan(Library library, UUID libraryOperationId) {
    var artworkRun =
        artworkRequestService.openLibraryOperationRun(
            scanDescription(library), ImageRefreshMode.PRESERVE, libraryOperationId);
    return openWith(library, artworkRun);
  }

  private FileDiscovery openWith(Library library, ArtworkRun artworkRun) {
    return FileDiscovery.builder()
        .library(library)
        .artworkRun(artworkRun)
        .probeRun(probeRuns.open())
        .seriesFolders(new SeriesFolderEvidence(ignoredFiles, videoExtensions))
        .listings(new SeasonListings(Map.of()))
        .build();
  }

  /**
   * Waits for a closed scan's probe results and its operation's primary artwork results, earlier
   * executions' included. The probe wait ends at the admission end; retries continue in the
   * background. Throws {@link LibraryScanFailedException} when results cannot be read.
   */
  public ScanResults awaitResults(FileDiscovery discovery, AdmissionEnd admissionEnd)
      throws InterruptedException {
    var libraryName = discovery.library().getName();
    try {
      return awaitRequiredResults(discovery, admissionEnd);
    } catch (ExecutionException exception) {
      if (exception.getCause() instanceof InterruptedException shutdown) {
        throw shutdown;
      }

      throw new LibraryScanFailedException(libraryName, exception.getCause());
    } catch (RuntimeException exception) {
      throw new LibraryScanFailedException(libraryName, exception);
    }
  }

  // Probes are checked while the artwork finishes, so each phase's timer stops with its own work.
  private ScanResults awaitRequiredResults(FileDiscovery discovery, AdmissionEnd admissionEnd)
      throws InterruptedException, ExecutionException {
    try (var executor = SystemWork.newExecutorRunningAsSystemActor("library-scan-probes-")) {
      var probes =
          executor.submit(() ->
              probeRuns.awaitResults(
                  discovery.probeRun(), scanDescription(discovery.library()), admissionEnd));
      try {
        var artwork = artworkRunWaiter.awaitLibraryOperationResults(discovery.artworkRun());
        return ScanResults.builder()
            .files(mediaFiles.countStatuses(discovery.probeRun().mediaFileIds()))
            .artwork(artwork)
            .probes(probes.get())
            .backgroundImagesPending(artworkRequestService.pendingBackgroundImages())
            .build();
      } finally {
        probes.cancel(true);
      }
    }
  }

  private static String scanDescription(Library library) {
    return "scan of library '" + library.getName() + "'";
  }
}
