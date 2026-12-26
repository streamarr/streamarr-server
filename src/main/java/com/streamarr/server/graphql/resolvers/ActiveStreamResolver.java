package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsMutation;
import com.netflix.graphql.dgs.DgsQuery;
import com.netflix.graphql.dgs.DgsSubscription;
import com.netflix.graphql.dgs.DgsTypeResolver;
import com.netflix.graphql.dgs.InputArgument;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.graphql.dto.ActiveStreamChangeDto;
import com.streamarr.server.graphql.dto.ActiveStreamDto;
import com.streamarr.server.graphql.dto.EndedActiveStreamDto;
import com.streamarr.server.graphql.mutation.InputPath;
import com.streamarr.server.graphql.mutation.MutationPayloads;
import com.streamarr.server.graphql.mutation.streaming.AdministrativelyEndPlaybackSessionError;
import com.streamarr.server.graphql.mutation.streaming.AdministrativelyEndPlaybackSessionInput;
import com.streamarr.server.graphql.mutation.streaming.AdministrativelyEndPlaybackSessionPayload;
import com.streamarr.server.graphql.subscriptions.ActiveStreamBroadcaster;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.streaming.activestream.ActiveStreamAdministrationService;
import com.streamarr.server.services.streaming.activestream.ActiveStreamService;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.reactivestreams.Publisher;

@DgsComponent
@RequiredArgsConstructor
public class ActiveStreamResolver {

  private final AuthorizationService authorizationService;
  private final ActiveStreamService activeStreams;
  private final ActiveStreamAdministrationService administration;
  private final ActiveStreamBroadcaster broadcaster;
  private final TitleVisibilityService titleVisibility;

  @DgsQuery
  public List<ActiveStreamDto> activeStreams() {
    var identity = authorizationService.currentIdentity();
    var streams =
        activeStreams.activeStreams(identity).stream().map(ActiveStreamDto::from).toList();
    return withVisibleTitles(identity, streams);
  }

  // Without a selected Profile a ServerAdmin sees the title under every active stream (ADR 0056).
  private List<ActiveStreamDto> withVisibleTitles(
      AuthenticatedIdentity identity, List<ActiveStreamDto> streams) {
    var titleIds =
        streams.stream()
            .map(ActiveStreamDto::media)
            .filter(Objects::nonNull)
            .<UUID>map(BaseCollectable::getId)
            .collect(Collectors.toSet());
    var visible = titleVisibility.visibleTitlesIfProfileSelected(identity, titleIds);
    return streams.stream().map(stream -> stream.namingOnly(visible)).toList();
  }

  // ServerAdmin authority is live, so each delivery checks it again and a subscriber that lost it
  // ends with the error before the change reaches it.
  @DgsSubscription
  public Publisher<ActiveStreamChangeDto> activeStreamsChanged() {
    var identity = authorizationService.currentIdentity();
    activeStreams.requireViewActiveStreams(identity);
    return broadcaster
        .getChanges()
        .register()
        .doOnNext(_ -> activeStreams.requireViewActiveStreams(identity))
        .map(change -> withVisibleTitle(identity, change));
  }

  @DgsMutation
  public AdministrativelyEndPlaybackSessionPayload administrativelyEndPlaybackSession(
      @InputArgument AdministrativelyEndPlaybackSessionInput input) {
    return MutationPayloads.withUuid(
        input.playbackSessionId(),
        id -> {
          administration.administrativelyEndPlaybackSession(
              authorizationService.currentIdentity(), id);
          return new AdministrativelyEndPlaybackSessionPayload(
              Optional.of(id.toString()), List.of());
        },
        () ->
            MutationPayloads.inputError(
                new AdministrativelyEndPlaybackSessionError.InvalidIdError(
                    "Enter a valid session ID.", InputPath.of("playbackSessionId")),
                AdministrativelyEndPlaybackSessionPayload::new));
  }

  private ActiveStreamChangeDto withVisibleTitle(
      AuthenticatedIdentity identity, ActiveStreamChangeDto change) {
    return switch (change) {
      case ActiveStreamDto stream -> withVisibleTitles(identity, List.of(stream)).getFirst();
      case EndedActiveStreamDto ended -> ended;
    };
  }

  @DgsTypeResolver(name = "ActiveStreamChange")
  public String resolveActiveStreamChange(ActiveStreamChangeDto change) {
    return switch (change) {
      case ActiveStreamDto _ -> "ActiveStream";
      case EndedActiveStreamDto _ -> "EndedActiveStream";
    };
  }

  @DgsTypeResolver(name = "ActiveStreamMedia")
  public String resolveActiveStreamMedia(Object media) {
    return switch (media) {
      case Movie _ -> "Movie";
      case Episode _ -> "Episode";
      default ->
          throw new IllegalArgumentException(
              "Unknown active stream media type: " + media.getClass().getSimpleName());
    };
  }
}
