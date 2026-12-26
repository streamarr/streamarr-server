package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The variant switches of one start of a stream session. They change under the session mutex, and a
 * reader without it gets the last change.
 */
final class VariantSwitches {
  private final AtomicReference<VariantSwitchState> state = new AtomicReference<>();
  private volatile boolean asksForRoomOnlyForMedia;
  private final AtomicReference<PlaylistPlace> playlistPlace = new AtomicReference<>();

  /** The place is vacant from when the started variant stops for another one until that starts. */
  private record PlaylistPlace(String started, boolean vacant, PlaceEnd end) {}

  /** The media-segment request that ends the place, after which a switch may stop its holder. */
  private enum PlaceEnd {
    FIRST_FOR_A_VARIANT_NOT_PLAYED,
    NEXT
  }

  Optional<VariantSwitchState> selection() {
    return Optional.ofNullable(state.get());
  }

  boolean newest(SegmentRequest request) {
    return selection()
        .filter(current -> current.latestRequest().arrival() == request.arrival())
        .isPresent();
  }

  /** Whether the player received a segment of the variant before, so no switch to it is pending. */
  boolean alreadyPlays(SegmentRequest delivered) {
    return plays(delivered.variantLabel());
  }

  /** From now on, a request asks for room only once the player requested a media segment. */
  void askForRoomOnlyForMedia() {
    asksForRoomOnlyForMedia = true;
  }

  /** Whether the request comes before the first one that may ask for room. */
  boolean comesTooEarlyToAskForRoom(SegmentRequest request) {
    return asksForRoomOnlyForMedia
        && latest().isEmpty()
        && SegmentNames.indexOf(request.segmentName()).isEmpty();
  }

  /**
   * The variant that the server started under the upload budget, or that took its place. A switch
   * keeps it, and an initialization request may stop it (ADR 0089), until the player requests a
   * media segment of a variant that it does not play, or any once a later playlist needs no holder.
   */
  Optional<String> playlistPlaceHolder() {
    return place().filter(place -> !place.vacant()).map(PlaylistPlace::started);
  }

  private Optional<PlaylistPlace> place() {
    return Optional.ofNullable(playlistPlace.get());
  }

  /** The holder, or the variant that gave up the place for one that then did not start. */
  Optional<String> startedForThePlaylist() {
    return place().map(PlaylistPlace::started);
  }

  /**
   * The variant that the server started under the upload budget, until the player requests its
   * first media segment, whichever variant that request names.
   */
  Optional<String> startedBeforeTheFirstMediaRequest() {
    return latest().isPresent() ? Optional.empty() : startedForThePlaylist();
  }

  /** Whether the request, for an initialization segment, may stop the holder (ADR 0089). */
  boolean mayTakePlaylistPlace(SegmentRequest request) {
    return !request.isAudioRendition()
        && SegmentNames.indexOf(request.segmentName()).isEmpty()
        && playlistPlaceHolder()
            .filter(holder -> !holder.equals(request.variantLabel()))
            .filter(holder -> !requestsMediaOf(holder))
            .isPresent();
  }

  // A served playlist can keep a variant that the player already plays or switches to.
  private boolean requestsMediaOf(String label) {
    return latest().map(SegmentRequest::variantLabel).filter(label::equals).isPresent();
  }

  void holdPlaylistPlace(String label) {
    playlistPlace.set(new PlaylistPlace(label, false, PlaceEnd.FIRST_FOR_A_VARIANT_NOT_PLAYED));
  }

  /** The holder stopped for a requested variant, which holds the place only once it starts. */
  void vacatePlaylistPlace() {
    place()
        .ifPresent(
            place -> playlistPlace.set(new PlaylistPlace(place.started(), true, place.end())));
  }

  void endPlaylistPlaceWithTheNextMediaRequest() {
    place()
        .ifPresent(place ->
            playlistPlace.set(new PlaylistPlace(place.started(), place.vacant(), PlaceEnd.NEXT)));
  }

  /** The first-listed variant is again the one that the stream session starts with. */
  void endPlaylistPlace() {
    playlistPlace.set(null);
  }

  boolean plays(String label) {
    return selection().flatMap(VariantSwitchState::playingLabel).filter(label::equals).isPresent();
  }

  /**
   * The variant that the player plays: the last one whose segment it received, or before the first
   * segment the one that it requests, or before the first request the one that the server started
   * for its playlist.
   */
  Optional<String> played() {
    // The first request appears before the place ends, so a read beside it finds one of them.
    var started = startedForThePlaylist();
    return selection()
        .map(current -> current.playingLabel().orElseGet(current::requestedLabel))
        .or(() -> started);
  }

  // A request for the played variant can come from before the player read the playlist that the
  // holder started for.
  boolean requested(SegmentRequest request) {
    var next =
        selection()
            .map(current -> current.requested(request))
            .orElseGet(() -> VariantSwitchState.firstRequest(request));
    state.set(next);
    var place = playlistPlace.get();
    if (place != null && (place.end() == PlaceEnd.NEXT || !plays(request.variantLabel()))) {
      endPlaylistPlace();
    }

    return next.startsSwitch();
  }

  Optional<SegmentRequest> latest() {
    return selection().map(VariantSwitchState::latestRequest);
  }

  boolean delivered(SegmentRequest request) {
    var switched = selection().flatMap(current -> current.delivered(request));
    if (switched.isEmpty()) {
      return false;
    }

    state.set(switched.get());
    return true;
  }
}
