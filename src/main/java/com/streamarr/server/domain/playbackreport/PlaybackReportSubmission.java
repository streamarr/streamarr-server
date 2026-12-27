package com.streamarr.server.domain.playbackreport;

import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * One press of Share. The client chooses the IDs of the playback session and of the submission, so
 * only together with the Profile do they name one report.
 */
@Builder
public record PlaybackReportSubmission(
    @NonNull UUID profileId, @NonNull UUID playbackSessionId, @NonNull UUID submissionId) {}
