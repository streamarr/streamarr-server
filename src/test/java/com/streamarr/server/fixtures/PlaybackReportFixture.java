package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.unknownFiguresBuilder;

import com.streamarr.server.domain.playbackreport.DecidedPlaybackMessage;
import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.streaming.PlaybackDecision;
import com.streamarr.server.services.streaming.PlaybackDelivery;
import com.streamarr.server.services.streaming.VideoFormat;
import com.streamarr.server.services.streaming.playbacksession.DecidedPlayback;
import com.streamarr.server.services.streaming.playbacksession.DecidedPlaybackMessages;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.UUID;
import lombok.experimental.UtilityClass;

@UtilityClass
public class PlaybackReportFixture {

  /** A report without a note or a figure, about a playback session of its own, shared now. */
  public static NewPlaybackReport.NewPlaybackReportBuilder newReportBuilder() {
    return NewPlaybackReport.builder()
        .sharedAt(Instant.now().truncatedTo(ChronoUnit.MICROS))
        .profileId(UUID.randomUUID())
        .playbackSessionId(UUID.randomUUID())
        .streamSessionId(UUID.randomUUID())
        .submissionId(UUID.randomUUID())
        .mediaFileId(UUID.randomUUID())
        .note(Optional.empty())
        .decidedPlayback(messageOf(decidedPlaybackBuilder().build()))
        .player(unknownFiguresBuilder().build())
        .capabilityDeclaration(Optional.of(defaultDeclarationBuilder().build()));
  }

  /** What a report stores of the server's decisions. */
  public static DecidedPlaybackMessage messageOf(DecidedPlayback decided) {
    return new DecidedPlaybackMessage(DecidedPlaybackMessages.toMessage(decided).toByteArray());
  }

  /** One format attempt that copies the source's video, as the client asked for. */
  public static DecidedPlayback.DecidedPlaybackBuilder decidedPlaybackBuilder() {
    return DecidedPlayback.builder()
        .requestedChoice(VideoQuality.AUTO)
        .playbackChoice(VideoQuality.AUTO)
        .formatChange(Optional.empty())
        .decisions(List.of(videoCopyDecisionBuilder().build()));
  }

  /** The first format attempt's decision to copy a 2160p HDR source without audio. */
  public static PlaybackDecision.PlaybackDecisionBuilder videoCopyDecisionBuilder() {
    var video =
        VideoFormat.builder()
            .codec("hevc")
            .width(3840)
            .height(2160)
            .frameRate(OptionalDouble.of(23.976))
            .bitrate(OptionalLong.of(61_200_000))
            .videoRange(VideoRange.PQ)
            .dolbyVision(true)
            .details(Optional.empty())
            .build();
    return PlaybackDecision.builder()
        .formatAttempt(1)
        .streamSessionId(UUID.randomUUID())
        .video(new PlaybackDecision.TrackDelivery<>(PlaybackDelivery.COPY, video, video))
        .audio(Optional.empty())
        .reasons(List.of(DecisionReason.DOLBY_VISION_NOT_DECLARED))
        .videoCapabilityEntryRefusals(List.of());
  }
}
