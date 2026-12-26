package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.PlaybackDecision;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import lombok.Builder;
import lombok.NonNull;

/**
 * A playback session as its viewer reads it, with no playback token, so that a server instance that
 * does not hold the playback session can show it too.
 */
@Builder
public record PlaybackSessionDetails(
    @NonNull UUID id,
    int formatAttemptCount,
    int maximumFormatAttempts,
    @NonNull VideoQuality requestedChoice,
    @NonNull VideoQuality playbackChoice,
    @NonNull Optional<PlaybackFormatChange> formatChange,
    @NonNull Optional<UploadBudgetCause> formatChangeCause,
    @NonNull List<VideoQuality> offeredChoices,
    @NonNull List<ImageSubtitleTrack> imageSubtitleTracks,
    @NonNull FormatAttempt currentFormatAttempt,
    @NonNull List<PlaybackDecision> decisions,
    @NonNull Optional<SwitchedTrack> trackSwitchFailure) {

  /**
   * {@code signedDecisions} signs the decisions of the snapshot's ready stream session with the
   * snapshot's choice, and {@code uploadBudgetUse} answers whether that stream session counts now.
   */
  public static PlaybackSessionDetails of(
      @NonNull PlaybackSessionSnapshot snapshot,
      @NonNull BiFunction<StreamSession, SignedChoice, String> signedDecisions,
      @NonNull Function<StreamSession, UploadBudgetUse> uploadBudgetUse) {
    return builder()
        .id(snapshot.playbackSessionId())
        .formatAttemptCount(snapshot.formatAttemptCount())
        .maximumFormatAttempts(snapshot.maximumFormatAttempts())
        .requestedChoice(snapshot.requestedChoice())
        .playbackChoice(snapshot.playbackChoice())
        .formatChange(snapshot.formatChange())
        .formatChangeCause(snapshot.formatChangeCause())
        .offeredChoices(snapshot.offeredChoices())
        .imageSubtitleTracks(snapshot.imageSubtitleTracks())
        .currentFormatAttempt(
            switch (snapshot.currentFormatAttempt()) {
              case PlaybackFormatAttempt.Pending(var registration) ->
                  new FormatAttempt.Pending(registration.streamSessionId());
              case PlaybackFormatAttempt.Ready(var session) ->
                  new FormatAttempt.Ready(
                      StreamSessionDetails.builderOf(session, snapshot.chosenAudioTrackPosition())
                          .signedDecisions(
                              signedDecisions.apply(session, SignedChoice.of(snapshot)))
                          .uploadBudgetUse(uploadBudgetUse.apply(session))
                          .build());
              case PlaybackFormatAttempt.Failed(var registration, var reason) ->
                  new FormatAttempt.Failed(registration.streamSessionId(), reason);
            })
        .decisions(snapshot.decisions())
        .trackSwitchFailure(snapshot.trackSwitchFailure())
        .build();
  }

  public sealed interface FormatAttempt {

    UUID streamSessionId();

    record Pending(@NonNull UUID streamSessionId) implements FormatAttempt {}

    record Ready(@NonNull StreamSessionDetails streamSession) implements FormatAttempt {

      @Override
      public UUID streamSessionId() {
        return streamSession.id();
      }
    }

    record Failed(@NonNull UUID streamSessionId, @NonNull PlaybackSessionFailure reason)
        implements FormatAttempt {}
  }
}
