package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.netflix.graphql.dgs.DgsSubscription;
import com.netflix.graphql.dgs.DgsTypeResolver;
import com.streamarr.server.graphql.dto.KeyedEdge;
import com.streamarr.server.graphql.dto.KeyedPlacement;
import com.streamarr.server.graphql.dto.PlaybackReportsChange;
import com.streamarr.server.graphql.dto.PlaybackReportsChangeDetails;
import com.streamarr.server.graphql.dto.RemovedFromList;
import com.streamarr.server.graphql.subscriptions.SubscriptionBroadcaster;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.playbackreport.PlaybackReportAdministrationService;
import graphql.schema.DataFetchingEnvironment;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.reactivestreams.Publisher;

/**
 * The live list of playback reports. A change carries only ids, and each of its fields reads what
 * it needs in one query when the change reaches its operation, however many reports it touched.
 */
@DgsComponent
@RequiredArgsConstructor
public class PlaybackReportSubscriptionResolver {

  private final AuthorizationService authorizationService;
  private final PlaybackReportAdministrationService playbackReports;
  private final PlaybackReportAdministrationResolver playbackReportResolver;
  private final SubscriptionBroadcaster<PlaybackReportsChange> playbackReportsChangeBroadcaster;

  // Authority is decided again before each change, so a former ServerAdmin hears no more and the
  // operation ends. The reads of its fields decide it too, as every read does.
  @DgsSubscription
  public Publisher<PlaybackReportsChangeDetails> playbackReportsChanged() {
    var identity = authorizationService.currentIdentity();
    playbackReports.requireViewPlaybackReports(identity);
    return playbackReportsChangeBroadcaster
        .register()
        .map(change -> {
          playbackReports.requireViewPlaybackReports(identity);
          return new PlaybackReportsChangeDetails(identity, change.playbackReportIds());
        });
  }

  @DgsData(parentType = "PlaybackReportsChange", field = "playbackReports")
  public List<KeyedPlacement> placements(DataFetchingEnvironment dfe) {
    PlaybackReportsChangeDetails change = dfe.getSource();
    var rows =
        playbackReports.changedPlaybackReports(
            change.reader(), Set.copyOf(change.playbackReportIds()));
    return change.playbackReportIds().stream()
        .map(id ->
            Optional.ofNullable(rows.get(id))
                .<KeyedPlacement>map(playbackReportResolver::edgeOf)
                .orElseGet(() -> new RemovedFromList(id)))
        .toList();
  }

  @DgsData(parentType = "PlaybackReportsChange", field = "unreadPlaybackReportCount")
  public Integer unreadPlaybackReportCount(DataFetchingEnvironment dfe) {
    PlaybackReportsChangeDetails change = dfe.getSource();
    return playbackReports.unreadPlaybackReportCount(change.reader());
  }

  @DgsTypeResolver(name = "PlaybackReportPlacement")
  public String placementType(KeyedPlacement placement) {
    return switch (placement) {
      case KeyedEdge<?> _ -> "PlaybackReportEdge";
      case RemovedFromList _ -> "RemovedFromList";
    };
  }
}
