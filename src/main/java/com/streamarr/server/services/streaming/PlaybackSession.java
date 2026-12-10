package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.VideoQuality;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;

@Builder
class PlaybackSession {
  final UUID id;
  final StartPlaybackSessionCommand command;
  final VideoQuality requestedChoice;
  // Every later format attempt follows the playback choice that plays now (ADR 0052).
  PlayingChoice choice;
  // The choice that the last format attempt that began plays when it encodes, which the
  // kept-video recovery repeats.
  PlayingChoice encodeChoice;
  PlaybackFormatAttempt current;
  // The tracks that every later format attempt plays, and the start position where it starts
  // until playback moves from it.
  ViewerChoices viewerChoices;
  @Builder.Default KnownMediaEnds knownMediaEnds = KnownMediaEnds.none();
  Instant lastAccessedAt;

  @Builder.Default Optional<String> softwareEncodeCodecFamily = Optional.empty();
  // The stream session that a track switch starts while the one it replaces stays current.
  @Builder.Default Optional<PendingReplacement> replacement = Optional.empty();
  @Builder.Default List<VideoQuality> offeredChoices = List.of();
  @Builder.Default List<ImageSubtitleTrack> imageSubtitleTracks = List.of();
  // Numbers each decision. It counts a track switch's format attempt (ADR 0043) and a software
  // continuation (ADR 0044), which the format-failure history does not count against the budget.
  @Builder.Default int startedFormatAttempts = 1;
  final FormatFailureHistory formatFailureHistory = new FormatFailureHistory();

  final Set<UUID> streamIds = new HashSet<>();
  // Each stream session that a track switch replaced while it played. A failure report reaches the
  // playback session through it until the playback session closes.
  final Map<UUID, RetiredStreamSession> retiredStreamSessions = new HashMap<>();
  // A retired format attempt can still take a timeline report until its stream session ends.
  final List<StreamSession> readyAttempts = new ArrayList<>();
  final List<PlaybackDecision> decisions = new ArrayList<>();
  // The reason that the format attempt before the pending one gives it: its failure, or a track
  // switch that its player could not make in direct play.
  @Builder.Default Optional<DecisionReason> pendingAttemptCause = Optional.empty();
  // Each track switch whose new stream session has not stored its first media segment, by that
  // stream session: the current one, and a replacement that starts beside it (ADR 0106).
  final Map<UUID, StartingTrackSwitch> startingTrackSwitches = new HashMap<>();
  // The switch that returned to the earlier track, named while its stream session is current.
  @Builder.Default Optional<ReturnedTrackSwitch> returnedTrackSwitch = Optional.empty();
  // Each switch's stream session that failed and returned, to the stream session its return
  // started, so that a switch whose call still runs answers with its own return's outcome.
  final Map<UUID, UUID> earlierChoiceStreamIds = new HashMap<>();
  // Each starting stream session whose hardware encoder failed before the playback session adopted
  // it. Its encode continues in software once the playback session adopts it (ADR 0100).
  final Set<UUID> hardwareEncoderFailedAsItStarted = new HashSet<>();
}
