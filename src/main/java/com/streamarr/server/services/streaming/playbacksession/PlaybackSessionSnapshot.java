package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.PlaybackDecision;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * {@code playbackChoice} is {@code requestedChoice}, or Auto once Original reaches an encode (ADR
 * 0052), and {@code formatChange} says why the output differs from the requested one. {@code
 * decisions} holds each started format attempt's decision, the initial format first (#751).
 */
@Builder
public record PlaybackSessionSnapshot(
    @NonNull UUID playbackSessionId,
    int formatAttemptCount,
    int maximumFormatAttempts,
    @NonNull VideoQuality requestedChoice,
    @NonNull VideoQuality playbackChoice,
    @NonNull Optional<PlaybackFormatChange> formatChange,
    @NonNull Optional<UploadBudgetCause> formatChangeCause,
    @NonNull List<VideoQuality> offeredChoices,
    @NonNull List<ImageSubtitleTrack> imageSubtitleTracks,
    @NonNull OptionalInt chosenAudioTrackPosition,
    @NonNull PlaybackFormatAttempt currentFormatAttempt,
    @NonNull List<PlaybackDecision> decisions,
    @NonNull Optional<SwitchedTrack> trackSwitchFailure) {}
