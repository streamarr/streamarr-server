package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.VideoQuality;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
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
  // Every format attempt starts at the start position until playback moves from it.
  Optional<Duration> startPosition;
  @Builder.Default Optional<Duration> fixedMediaEnd = Optional.empty();
  // Where every source stream ended, once a copy found it. No track plays past it (ADR 0064).
  @Builder.Default Optional<Duration> sourceEnd = Optional.empty();
  Instant lastAccessedAt;
  // The audio track that the viewer switched to during direct play, which every later format
  // attempt plays.
  @Builder.Default OptionalInt audioTrackPosition = OptionalInt.empty();

  // The subtitle choice that the viewer made, which every later format attempt starts on.
  @Builder.Default
  SubtitleTrackChoice subtitleTrackChoice = new SubtitleTrackChoice.LanguagePreferences();

  // The video operations of the current format attempt, which its replacement keeps.
  @Builder.Default
  VideoFormatConstraint videoFormatConstraint = VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE;

  @Builder.Default Optional<String> softwareEncodeCodecFamily = Optional.empty();
  // The stream session that a track switch starts while the one it replaces stays current.
  @Builder.Default Optional<PendingReplacement> replacement = Optional.empty();
  @Builder.Default List<VideoQuality> offeredChoices = List.of();
  @Builder.Default List<ImageSubtitleTrack> imageSubtitleTracks = List.of();
  // The format attempts that count against the budget. A track switch's format attempt does
  // not (ADR 0043), nor does a software continuation after a hardware encoder failure (ADR 0044),
  // so it differs from startedFormatAttempts, which numbers each decision.
  @Builder.Default int formatAttemptCount = 1;
  @Builder.Default int startedFormatAttempts = 1;
  final Set<String> excludedEncodeCodecFamilies = new HashSet<>();
  final Set<EncodeFormat> excludedEncodeFormats = new HashSet<>();
  // The streams that copied-streams-without-samples failures named, which every later format
  // attempt's decision treats as ending early (ADR 0094).
  final Set<Integer> streamsEndingEarly = new HashSet<>();

  final Set<UUID> streamIds = new HashSet<>();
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
}
