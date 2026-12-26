package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.netflix.graphql.dgs.DgsSubscription;
import com.netflix.graphql.dgs.DgsTypeResolver;
import com.netflix.graphql.dgs.InputArgument;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.Library;
import com.streamarr.server.exceptions.InvalidIdException;
import com.streamarr.server.graphql.cursor.LibraryItemCursors;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.dto.ListPlacement;
import com.streamarr.server.graphql.dto.OrderedEdge;
import com.streamarr.server.graphql.dto.RemovedFromList;
import com.streamarr.server.graphql.inputs.MediaFilterInput;
import com.streamarr.server.graphql.inputs.MediaFilterMapper;
import com.streamarr.server.graphql.inputs.MediaFilterRequest;
import com.streamarr.server.graphql.inputs.MediaSortInput;
import com.streamarr.server.graphql.subscriptions.KeyedSubscriptionBroadcaster;
import com.streamarr.server.graphql.subscriptions.LibraryContentsBroadcasters;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.events.library.LibraryItemAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemChangedEvent;
import com.streamarr.server.services.events.library.LibraryItemRemovedEvent;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.services.library.LibraryContentsService;
import com.streamarr.server.services.library.LibraryCountsService;
import com.streamarr.server.services.library.RestrictedCounts;
import graphql.execution.DataFetcherResult;
import graphql.schema.DataFetchingEnvironment;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;

@DgsComponent
@Builder
@RequiredArgsConstructor
public class LibraryContentsSubscriptionResolver {

  private final AuthorizationService authorization;
  private final LibraryContentsService contents;
  private final LibraryCountsService counts;
  private final LibraryContentsBroadcasters broadcasters;
  private final RelayConnectionAdapter connections;

  @DgsSubscription
  public Publisher<LibraryItemAddedEvent> libraryItemAdded(@InputArgument String libraryId) {
    return registerForItems(libraryId, broadcasters.getAdditions());
  }

  @DgsData(parentType = "LibraryItemChange")
  public Optional<BaseCollectable<?>> item(DataFetchingEnvironment environment) {
    return contents.findItem(authorization.currentIdentity(), environment.getSource());
  }

  @DgsData(parentType = "LibraryItemChange")
  public ListPlacement placement(
      @InputArgument MediaSortInput sort,
      @InputArgument MediaFilterInput filter,
      DataFetchingEnvironment environment) {
    LibraryItemChangedEvent change = environment.getSource();
    var effectiveFilter =
        MediaFilterMapper.from(
            MediaFilterRequest.builder()
                .libraryId(change.libraryId())
                .profileId(authorization.requireProfile())
                .sort(sort)
                .filter(filter)
                .build());
    return contents
        .findMatchingRow(authorization.currentIdentity(), change, effectiveFilter)
        .<ListPlacement>map(row ->
            connections.toEdge(
                row,
                LibraryItemCursors.listOf(effectiveFilter),
                LibraryItemCursors.orderOf(effectiveFilter)))
        .orElseGet(() -> new RemovedFromList(change.itemId()));
  }

  @DgsTypeResolver(name = "LibraryItemPlacement")
  public String placementType(ListPlacement placement) {
    return switch (placement) {
      case OrderedEdge<?> _ -> "MediaEdge";
      case RemovedFromList _ -> "RemovedFromList";
    };
  }

  @DgsSubscription
  public Publisher<LibraryItemUpdatedEvent> libraryItemUpdated(@InputArgument String libraryId) {
    var profileId = authorization.currentIdentity().profileId();
    return registerForItems(
        libraryId, broadcasters.getUpdates(), change -> change.audience().includes(profileId));
  }

  private UUID parseId(String id) {
    try {
      return UUID.fromString(id);
    } catch (IllegalArgumentException _) {
      throw new InvalidIdException(id);
    }
  }

  @DgsSubscription
  public Publisher<LibraryItemRemovedEvent> libraryItemRemoved(@InputArgument String libraryId) {
    return registerForItems(libraryId, broadcasters.getRemovals());
  }

  @DgsSubscription
  public Publisher<DataFetcherResult<Library>> libraryItemCountChanged(
      @InputArgument String libraryId) {
    var identity = authorization.currentIdentity();
    contents.requireSubscriptionProfile(identity);
    var library = parseId(libraryId);
    var known = new AtomicReference<>(counts.findRestrictedCounts(identity, library));
    var notices =
        broadcasters
            .getItemCountChanges()
            .register(
                library,
                () -> contents.findLibrary(library).isPresent(),
                () -> missedChange(identity, library, known));
    return notices.handle((id, sink) -> {
      var current = counts.findRestrictedCounts(identity, id);
      var earlier = known.getAndSet(current);
      // A notice with the same counts would tell a restricted Profile that a hidden item changed.
      if (current.isPresent() && earlier.filter(current.get()::showsTheSameAs).isPresent()) {
        return;
      }

      contents.findLibrary(id).ifPresent(changed -> sink.next(countNotice(changed, current)));
    });
  }

  // Compares once after the registration, and keeps those counts for the next notice. They also
  // hold a title that came before the registration and is hidden for now.
  private Optional<UUID> missedChange(
      AuthenticatedIdentity identity,
      UUID library,
      AtomicReference<Optional<RestrictedCounts>> known) {
    var before = known.get();
    if (before.isEmpty()) {
      return Optional.empty();
    }

    var now = counts.findRestrictedCounts(identity, library);
    var changed = now.filter(found -> !found.showsTheSameAs(before.get())).isPresent();
    // Without earlier counts the next notice comes in any case.
    var next = changed ? Optional.<RestrictedCounts>empty() : now;
    if (known.compareAndSet(before, next)) {
      return changed ? Optional.of(library) : Optional.empty();
    }

    // A notice ran meanwhile and compared with the older counts, so the operation compares again.
    known.set(next);
    return Optional.of(library);
  }

  // The compared counts go with the notice. Counts read again could already hold a later change,
  // whose own notice would then compare equal and never come.
  private static DataFetcherResult<Library> countNotice(
      Library library, Optional<RestrictedCounts> compared) {
    var notice = DataFetcherResult.<Library>newResult().data(library);
    compared.ifPresent(notice::localContext);
    return notice.build();
  }

  private <T extends LibraryItemChangedEvent> Flux<T> registerForItems(
      String libraryId, KeyedSubscriptionBroadcaster<UUID, T> broadcaster) {
    return registerForItems(libraryId, broadcaster, _ -> true);
  }

  private <T extends LibraryItemChangedEvent> Flux<T> registerForItems(
      String libraryId, KeyedSubscriptionBroadcaster<UUID, T> broadcaster, Predicate<T> concerns) {
    var identity = authorization.currentIdentity();
    return register(libraryId, broadcaster)
        .filter(concerns.and(change -> contents.mayLearnOf(identity, change)));
  }

  private <T> Flux<T> register(
      String libraryId, KeyedSubscriptionBroadcaster<UUID, T> broadcaster) {
    contents.requireSubscriptionProfile(authorization.currentIdentity());
    var id = parseId(libraryId);
    return broadcaster.register(id, () -> contents.findLibrary(id).isPresent());
  }
}
