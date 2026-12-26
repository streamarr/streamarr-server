package com.streamarr.server.services.playbackreport;

import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.domain.playbackreport.PlaybackReportSubmission;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.playbackreport.SharePlaybackReportRejection.NoteTooLong;
import com.streamarr.server.services.playbackreport.SharePlaybackReportRejection.PlaybackReportLimitReached;
import com.streamarr.server.services.playbackreport.SharePlaybackReportRejection.PlaybackSessionMissing;
import com.streamarr.server.services.playbackreport.SharePlaybackReportRejection.PlayerFigureInvalid;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangedEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionRequest;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.ReportablePlayback;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Playback reports that viewers share with the ServerAdmins from the playback-data panel (ADR
 * 0088). A viewer shares a report about a playback session they own; only a ServerAdmin reads one.
 */
@Service
@RequiredArgsConstructor
public class PlaybackReportService {

  /** The longest note, in Unicode code points. */
  static final int MAXIMUM_NOTE_LENGTH = 280;

  /** How many reports a Profile may share within {@link #LIMIT_WINDOW}. */
  static final int MAXIMUM_REPORTS = 20;

  private static final Duration LIMIT_WINDOW = Duration.ofHours(24);

  private final AuthorizationService authorizationService;
  private final ProfileRepository profileRepository;
  private final PlaybackSessionService playbackSessions;
  private final PlaybackReportRepository playbackReportRepository;
  private final PlaybackReportNotifications notifications;
  private final Clock clock;
  private final ApplicationEventPublisher events;

  /**
   * Stores the viewer's figures and note with what the server decided for the playback session. The
   * same live facts as for playback decide whether the viewer may. While the playback session is
   * open, a resend gets the report stored for it, whatever the limit says.
   */
  @Transactional
  public Outcome<UUID, SharePlaybackReportRejection> sharePlaybackReport(
      @NonNull SharePlaybackReportCommand command) {
    var profileId = authorizationService.requireProfile(command.identity());
    // The lock keeps the Profile until the report is stored. One share of the Profile waits for the
    // other, so a resend finds the first report, and the limit counts it. A Profile that is already
    // gone may not play, so the decision about playback below answers for it.
    profileRepository.lockWhileReferenced(profileId);
    var playback =
        playbackSessions.reportable(
            PlaybackSessionRequest.builder()
                .playbackSessionId(command.playbackSessionId())
                .identity(command.identity())
                .build(),
            command.streamSessionId());
    var note = noteOf(command);
    var invalid = invalidInput(command, note);
    if (!invalid.isEmpty()) {
      return Outcome.rejected(invalid);
    }

    if (playback.isEmpty()) {
      return Outcome.rejected(new PlaybackSessionMissing());
    }

    var stored =
        playbackReportRepository.findIdOfSubmission(
            PlaybackReportSubmission.builder()
                .profileId(profileId)
                .playbackSessionId(command.playbackSessionId())
                .submissionId(command.submissionId())
                .build());
    if (stored.isPresent()) {
      return Outcome.accepted(stored.get());
    }

    var decided = playback.get().decided();
    if (decided.isEmpty()) {
      return Outcome.rejected(new PlaybackSessionMissing());
    }

    if (hasReachedLimit(profileId)) {
      return Outcome.rejected(new PlaybackReportLimitReached());
    }

    var report =
        newReport(command, playback.get())
            .profileId(profileId)
            .note(note)
            .decidedPlayback(DecidedPlaybackCodec.encode(decided.get()))
            .build();
    var playbackReportId = playbackReportRepository.save(report);
    notifications.reportShared(playbackReportId, report);
    events.publishEvent(new PlaybackReportsChangedEvent(List.of(playbackReportId)));
    return Outcome.accepted(playbackReportId);
  }

  private boolean hasReachedLimit(UUID profileId) {
    var since = clock.instant().minus(LIMIT_WINDOW);
    return playbackReportRepository.countSharedSince(profileId, since) >= MAXIMUM_REPORTS;
  }

  // PostgreSQL text holds no NUL character.
  private static Optional<String> noteOf(SharePlaybackReportCommand command) {
    return command
        .note()
        .map(note -> note.replace("\0", "").strip())
        .filter(note -> !note.isEmpty());
  }

  private static List<SharePlaybackReportRejection> invalidInput(
      SharePlaybackReportCommand command, Optional<String> note) {
    var noteTooLong =
        note.filter(text -> text.codePointCount(0, text.length()) > MAXIMUM_NOTE_LENGTH)
            .map(_ -> new NoteTooLong(MAXIMUM_NOTE_LENGTH));
    var invalidFigures =
        PlayerFiguresCheck.invalidFigures(command.player()).stream().map(PlayerFigureInvalid::new);
    return Stream.<SharePlaybackReportRejection>concat(noteTooLong.stream(), invalidFigures)
        .toList();
  }

  private NewPlaybackReport.NewPlaybackReportBuilder newReport(
      SharePlaybackReportCommand command, ReportablePlayback playback) {
    return NewPlaybackReport.builder()
        .sharedAt(clock.instant())
        .playbackSessionId(command.playbackSessionId())
        .streamSessionId(command.streamSessionId())
        .submissionId(command.submissionId())
        .mediaFileId(playback.mediaFileId())
        .player(command.player())
        .capabilityDeclaration(playback.capabilityDeclaration());
  }
}
