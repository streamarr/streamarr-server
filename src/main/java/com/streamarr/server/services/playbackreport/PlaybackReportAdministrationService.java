package com.streamarr.server.services.playbackreport;

import com.streamarr.server.domain.pagination.Row;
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
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangedEvent;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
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
  private final ApplicationEventPublisher events;

  /** Refuses a session that may not follow the playback reports. */
  public void requireViewPlaybackReports(@NonNull AuthenticatedIdentity identity) {
    authorizationService.requireAllowed(identity, new Intent.ViewPlaybackReports());
  }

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
    if (playbackReportRepository.markRead(playbackReportId, clock.instant())) {
      events.publishEvent(new PlaybackReportsChangedEvent(List.of(playbackReportId)));
    }

    return playbackReportRepository
        .findById(playbackReportId)
        .map(PlaybackReport::of)
        .<Outcome<PlaybackReport, MarkPlaybackReportReadRejection>>map(Outcome::accepted)
        .orElseGet(() -> Outcome.rejected(new PlaybackReportMissing()));
  }

  /** The stored reports among the ids, by id, each at its place in the list. */
  public Map<UUID, Row<PlaybackReport>> changedPlaybackReports(
      @NonNull AuthenticatedIdentity identity, @NonNull Set<UUID> playbackReportIds) {
    authorizationService.requireAllowed(identity, new Intent.ViewPlaybackReports());
    return playbackReportRepository.rowsWithIds(playbackReportIds).stream()
        .map(row -> new Row<>(PlaybackReport.of(row.item()), row.position()))
        .collect(Collectors.toMap(row -> row.item().stored().id(), Function.identity()));
  }
}
