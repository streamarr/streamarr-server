package com.streamarr.server.services.playbackreport;

import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PageRequest;
import com.streamarr.server.services.pagination.Pager;
import com.streamarr.server.services.pagination.ServerScope;
import com.streamarr.server.services.playbackreport.MarkPlaybackReportReadRejection.PlaybackReportMissing;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The playback reports that viewers shared, for a ServerAdmin to read (ADR 0088). */
@Service
@RequiredArgsConstructor
public class PlaybackReportAdministrationService {

  private final AuthorizationService authorizationService;
  private final PlaybackReportRepository playbackReportRepository;
  private final PlaybackReportList playbackReportList;
  private final Clock clock;

  public ListPage<PlaybackReport> playbackReports(
      @NonNull AuthenticatedIdentity identity, @NonNull PageRequest request) {
    authorizationService.requireAllowed(identity, new Intent.ViewPlaybackReports());
    return Pager.page(playbackReportList, ServerScope.SERVER, request).map(PlaybackReport::of);
  }

  public Optional<PlaybackReport> playbackReport(
      @NonNull AuthenticatedIdentity identity, @NonNull UUID playbackReportId) {
    authorizationService.requireAllowed(identity, new Intent.ViewPlaybackReports());
    return playbackReportRepository.findById(playbackReportId).map(PlaybackReport::of);
  }

  public int unreadPlaybackReportCount(@NonNull AuthenticatedIdentity identity) {
    authorizationService.requireAllowed(identity, new Intent.ViewPlaybackReports());
    return playbackReportRepository.countUnread();
  }

  /** Marks the report read for every ServerAdmin. It keeps the time of the first mark. */
  @Transactional
  public Outcome<PlaybackReport, MarkPlaybackReportReadRejection> markPlaybackReportRead(
      @NonNull AuthenticatedIdentity identity, @NonNull UUID playbackReportId) {
    authorizationService.requireAllowed(identity, new Intent.MarkPlaybackReportRead());
    playbackReportRepository.markRead(playbackReportId, clock.instant());
    return playbackReportRepository
        .findById(playbackReportId)
        .map(PlaybackReport::of)
        .<Outcome<PlaybackReport, MarkPlaybackReportReadRejection>>map(Outcome::accepted)
        .orElseGet(() -> Outcome.rejected(new PlaybackReportMissing()));
  }
}
