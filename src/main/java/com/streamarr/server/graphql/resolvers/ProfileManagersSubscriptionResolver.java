package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsSubscription;
import com.netflix.graphql.dgs.DgsTypeResolver;
import com.netflix.graphql.dgs.InputArgument;
import com.streamarr.server.domain.auth.WaitingInvitationChange;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.graphql.Ids;
import com.streamarr.server.graphql.cursor.ManagerListCursors;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.dto.KeyedEdge;
import com.streamarr.server.graphql.dto.KeyedPlacement;
import com.streamarr.server.graphql.dto.ManagerInvitationDetails;
import com.streamarr.server.graphql.dto.ProfileListChange;
import com.streamarr.server.graphql.dto.ProfileManagerDetails;
import com.streamarr.server.graphql.dto.RemovedFromList;
import com.streamarr.server.graphql.subscriptions.KeyedSubscriptionBroadcaster;
import com.streamarr.server.graphql.subscriptions.ManagerInvitationAudience;
import com.streamarr.server.graphql.subscriptions.SubscriptionPayloads;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import com.streamarr.server.services.identity.ManagerListChange;
import com.streamarr.server.services.identity.ManagerListChangesService;
import com.streamarr.server.services.identity.ManagerListOrder;
import graphql.execution.DataFetcherResult;
import graphql.schema.DataFetchingEnvironment;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.reactivestreams.Publisher;
import reactor.core.publisher.SynchronousSink;

@DgsComponent
@RequiredArgsConstructor
public class ProfileManagersSubscriptionResolver {

  private final AuthorizationService authorizationService;
  private final ManagerListChangesService managerListChanges;
  private final KeyedSubscriptionBroadcaster<UUID, ProfileManagerChangedEvent>
      profileManagerChangeBroadcaster;
  private final KeyedSubscriptionBroadcaster<ManagerInvitationAudience, WaitingInvitationChange>
      managerInvitationChangeBroadcaster;
  private final RelayConnectionAdapter relayConnectionAdapter;
  private final SubscriptionPayloads payloads;

  // Each change is decided again as it is delivered. A reader who may no longer read the list gets
  // nothing, and hears the changes again once they may: neither is told to the open operation.
  @DgsSubscription
  public Publisher<DataFetcherResult<ProfileListChange>> profileManagerChanged(
      @InputArgument String profileId, DataFetchingEnvironment field) {
    var identity = authorizationService.currentIdentity();
    var profile = Ids.parseUuid(profileId);
    managerListChanges.requireViewManagers(identity, profile);
    return profileManagerChangeBroadcaster
        .register(profile)
        .handle(
            (event, delivery) -> deliver(field, delivery, () -> managerChange(identity, event)));
  }

  @DgsSubscription
  public Publisher<DataFetcherResult<ProfileListChange>> managerInvitationChanged(
      @InputArgument String profileId, DataFetchingEnvironment field) {
    var identity = authorizationService.currentIdentity();
    var profile = Ids.parseUuid(profileId);
    var reader = managerListChanges.requireViewInvitations(identity, profile);
    return managerInvitationChangeBroadcaster
        .register(new ManagerInvitationAudience(profile, reader))
        .handle((change, delivery) ->
            deliver(field, delivery, () -> invitationChange(identity, change)));
  }

  @DgsTypeResolver(name = "ProfileManagerPlacement")
  public String managerPlacementType(KeyedPlacement placement) {
    return typeOf(placement, "ProfileManagerEdge");
  }

  @DgsTypeResolver(name = "ManagerInvitationPlacement")
  public String invitationPlacementType(KeyedPlacement placement) {
    return typeOf(placement, "ManagerInvitationEdge");
  }

  private static String typeOf(KeyedPlacement placement, String edgeType) {
    return switch (placement) {
      case KeyedEdge<?> _ -> edgeType;
      case RemovedFromList _ -> "RemovedFromList";
    };
  }

  // A read that fails is delivered as its errors, so it never passes for a change that the reader
  // may not read, which is not delivered at all.
  private void deliver(
      DataFetchingEnvironment field,
      SynchronousSink<DataFetcherResult<ProfileListChange>> delivery,
      Supplier<Optional<ProfileListChange>> change) {
    var read = payloads.read(field, () -> change.get().orElse(null));
    if (read.getData() != null || read.hasErrors()) {
      delivery.next(read);
    }
  }

  private Optional<ProfileListChange> managerChange(
      AuthenticatedIdentity identity, ProfileManagerChangedEvent event) {
    return managerListChanges
        .managerChange(identity, event)
        .map(change ->
            shown(
                change,
                row ->
                    relayConnectionAdapter.toKeyedEdge(
                        row.map(ProfileManagerDetails::from),
                        ManagerListCursors.managersOf(change.profileId()),
                        ManagerListOrder.MANAGERS)));
  }

  private Optional<ProfileListChange> invitationChange(
      AuthenticatedIdentity identity, WaitingInvitationChange waiting) {
    return managerListChanges
        .invitationChange(identity, waiting)
        .map(change ->
            shown(
                change,
                row ->
                    relayConnectionAdapter.toKeyedEdge(
                        row.map(
                            listed -> ManagerInvitationDetails.from(listed, identity.accountId())),
                        ManagerListCursors.invitationsOf(change.profileId()),
                        ManagerListOrder.INVITATIONS)));
  }

  private static <T> ProfileListChange shown(
      ManagerListChange<T> change, Function<Row<T>, KeyedPlacement> edgeOf) {
    var placement = change.row().map(edgeOf).orElseGet(() -> new RemovedFromList(change.itemId()));
    return new ProfileListChange(change.profileId(), placement);
  }
}
