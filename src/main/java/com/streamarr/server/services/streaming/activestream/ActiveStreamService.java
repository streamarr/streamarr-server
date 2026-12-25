package com.streamarr.server.services.streaming.activestream;

import com.streamarr.server.domain.BaseAuditableEntity;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaTimeRange;
import com.streamarr.server.domain.streaming.PlaybackSnapshot;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionActivity;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playlist.UploadBudget;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * The active streams for a ServerAdmin (#751): every playback session that plays or prepares a
 * stream on this server instance, or on another one whose snapshot this instance keeps, with no
 * history of ended ones.
 */
@Service
@Builder
@RequiredArgsConstructor
public class ActiveStreamService {

  private final AuthorizationService authorizationService;
  private final PlaybackSessionService playbackSessions;
  private final ActiveStreamSnapshots snapshots;
  private final JobAttemptControl jobAttemptControl;
  private final ProducerLifecycleService producerLifecycle;
  private final UploadBudget uploadBudget;
  private final ProfileRepository profileRepository;
  private final AuthSessionRepository authSessionRepository;
  private final MediaFileRepository mediaFileRepository;
  private final MovieRepository movieRepository;
  private final EpisodeRepository episodeRepository;

  /** Requires a ServerAdmin on a session that is not device-bound. */
  public void requireViewActiveStreams(@NonNull AuthenticatedIdentity identity) {
    authorizationService.requireAllowed(identity, new Intent.ViewActiveStreams());
  }

  /**
   * Every active stream, once per playback session, for a ServerAdmin on a session that is not
   * device-bound.
   */
  public List<ActiveStream> activeStreams(@NonNull AuthenticatedIdentity identity) {
    requireViewActiveStreams(identity);
    var local = localActivity();
    var playingHere =
        local.stream().map(PlaybackSessionActivity::playbackSessionId).collect(Collectors.toSet());
    var elsewhere = new LinkedHashMap<UUID, ActiveStreamState>();
    snapshots.activeStreams().stream()
        .filter(state -> !playingHere.contains(state.playbackSessionId()))
        .forEach(state -> elsewhere.putIfAbsent(state.playbackSessionId(), state));
    var descriptions =
        descriptionsOf(
            Stream.concat(
                    local.stream().map(StoredKeys::of),
                    elsewhere.values().stream().map(StoredKeys::of))
                .toList());
    return Stream.concat(local.stream().map(this::stateOf), elsewhere.values().stream())
        .map(descriptions::describe)
        .toList();
  }

  /** The active streams that this server instance plays, as its snapshot carries them. */
  List<ActiveStreamState> localActiveStreams() {
    return localActivity().stream().map(this::stateOf).toList();
  }

  /**
   * The playback session as an active stream, or empty once it ended or failed. The caller has
   * already required a ServerAdmin.
   */
  public Optional<ActiveStream> activeStream(@NonNull UUID playbackSessionId) {
    return localActivity(playbackSessionId)
        .map(this::describe)
        .or(() -> snapshots.activeStream(playbackSessionId).map(this::describe));
  }

  /**
   * The produced range of the playback session's active stream, or empty when it has none or the
   * stream ended or failed. The caller has already required a ServerAdmin.
   */
  public Optional<MediaTimeRange> producedRange(@NonNull UUID playbackSessionId) {
    return localActivity(playbackSessionId)
        .map(activity -> readySession(activity).flatMap(this::producedRangeOf))
        .orElseGet(() ->
            snapshots.activeStream(playbackSessionId).flatMap(ActiveStreamState::producedRange));
  }

  private List<PlaybackSessionActivity> localActivity() {
    return playbackSessions.activity().stream().filter(ActiveStreamService::isActive).toList();
  }

  // A playback session that moved here can still show in the snapshot of the instance it left.
  private Optional<PlaybackSessionActivity> localActivity(UUID playbackSessionId) {
    return playbackSessions.activity(playbackSessionId).filter(ActiveStreamService::isActive);
  }

  // A failed playback session plays nothing, though its client has not closed it yet.
  private static boolean isActive(PlaybackSessionActivity activity) {
    return !(activity.currentFormatAttempt() instanceof PlaybackFormatAttempt.Failed);
  }

  // Reads PostgreSQL before the stream's state, so a read carries the latest produced range.
  private ActiveStream describe(PlaybackSessionActivity activity) {
    var descriptions = descriptionsOf(List.of(StoredKeys.of(activity)));
    return descriptions.describe(stateOf(activity));
  }

  private ActiveStream describe(ActiveStreamState state) {
    return descriptionsOf(List.of(StoredKeys.of(state))).describe(state);
  }

  private ActiveStreamState stateOf(PlaybackSessionActivity activity) {
    var authority = activity.authority();
    var ready = readySession(activity);
    return ActiveStreamState.builder()
        .playbackSessionId(activity.playbackSessionId())
        .accountId(authority.accountId())
        .profileId(authority.profileId())
        .authSessionId(authority.authSessionId())
        .mediaFileId(activity.mediaFileId())
        .timeline(ready.map(StreamSession::getPlaybackSnapshot).map(ActiveStreamService::timeline))
        .decision(activity.decision())
        .producedRange(ready.flatMap(this::producedRangeOf))
        .workers(ready.map(this::workersOf).orElseGet(List::of))
        .countedBitrate(uploadBudget.countedBitrate(activity.playbackSessionId()))
        .build();
  }

  private static ActiveStream.Timeline timeline(PlaybackSnapshot snapshot) {
    return new ActiveStream.Timeline(snapshot.positionSeconds(), snapshot.state());
  }

  // What a stream names in PostgreSQL: its Profile, the viewer's sign-in and its media file.
  private record StoredKeys(UUID profileId, UUID authSessionId, UUID mediaFileId) {

    private static StoredKeys of(PlaybackSessionActivity activity) {
      var authority = activity.authority();
      return new StoredKeys(
          authority.profileId(), authority.authSessionId(), activity.mediaFileId());
    }

    private static StoredKeys of(ActiveStreamState state) {
      return new StoredKeys(state.profileId(), state.authSessionId(), state.mediaFileId());
    }
  }

  private Descriptions descriptionsOf(List<StoredKeys> keys) {
    return new Descriptions(
        byId(profileRepository.findAllById(ids(keys, StoredKeys::profileId))),
        byId(authSessionRepository.findAllById(ids(keys, StoredKeys::authSessionId))),
        mediaByMediaFileId(ids(keys, StoredKeys::mediaFileId)));
  }

  private record Descriptions(
      Map<UUID, Profile> profiles,
      Map<UUID, AuthSession> authSessions,
      Map<UUID, BaseCollectable<?>> media) {

    private ActiveStream describe(ActiveStreamState state) {
      return ActiveStream.builder()
          .playbackSessionId(state.playbackSessionId())
          .profileId(state.profileId())
          .profileName(Optional.ofNullable(profiles.get(state.profileId())).map(Profile::getName))
          .deviceName(
              Optional.ofNullable(authSessions.get(state.authSessionId()))
                  .map(AuthSession::getDeviceName))
          .mediaFileId(state.mediaFileId())
          .media(Optional.ofNullable(media.get(state.mediaFileId())))
          .timeline(state.timeline())
          .decision(state.decision())
          .producedRange(state.producedRange())
          .workers(state.workers())
          .build();
    }
  }

  // One read of the media files and one each of their movies and episodes, however many streams.
  private Map<UUID, BaseCollectable<?>> mediaByMediaFileId(List<UUID> mediaFileIds) {
    var mediaIdByMediaFileId =
        mediaFileRepository.findAllById(mediaFileIds).stream()
            .filter(file -> file.getMediaId() != null)
            .collect(Collectors.toMap(MediaFile::getId, MediaFile::getMediaId));
    var mediaIds = mediaIdByMediaFileId.values().stream().distinct().toList();
    Map<UUID, BaseCollectable<?>> mediaById = new HashMap<>();
    movieRepository.findAllById(mediaIds).forEach(movie -> mediaById.put(movie.getId(), movie));
    episodeRepository
        .findAllById(mediaIds)
        .forEach(episode -> mediaById.put(episode.getId(), episode));
    return mediaIdByMediaFileId.entrySet().stream()
        .filter(entry -> mediaById.containsKey(entry.getValue()))
        .collect(Collectors.toMap(Map.Entry::getKey, entry -> mediaById.get(entry.getValue())));
  }

  private static Optional<StreamSession> readySession(PlaybackSessionActivity activity) {
    if (activity.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session)) {
      return Optional.of(session);
    }

    return Optional.empty();
  }

  // Around the position that the client last reported, on the same media timeline.
  private Optional<MediaTimeRange> producedRangeOf(StreamSession session) {
    var position = Duration.ofSeconds(session.getPlaybackSnapshot().positionSeconds());
    return producerLifecycle.producedRangeAround(session, position);
  }

  private List<String> workersOf(StreamSession session) {
    return session.getVariantHandles().keySet().stream()
        .sorted()
        .map(label -> jobAttemptControl.runningExecutionTarget(session.getRegistration(), label))
        .flatMap(Optional::stream)
        .map(ExecutionTargetId::value)
        .distinct()
        .toList();
  }

  private static List<UUID> ids(List<StoredKeys> keys, Function<StoredKeys, UUID> id) {
    return keys.stream().map(id).distinct().toList();
  }

  private static <T extends BaseAuditableEntity<T>> Map<UUID, T> byId(Collection<T> entities) {
    return entities.stream()
        .collect(Collectors.toMap(BaseAuditableEntity::getId, Function.identity()));
  }
}
