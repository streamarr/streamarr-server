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
  private volatile boolean keepingLeft;
  private volatile String playlistPlaceHolder;

  Optional<VariantSwitchState> selection() {
    return Optional.ofNullable(state.get());
  }

  boolean newest(SegmentRequest request) {
    return selection()
        .filter(current -> current.latestRequest().arrival() == request.arrival())
        .isPresent();
  }

  boolean noSwitchPending(SegmentRequest delivered) {
    return plays(delivered.variantLabel()) && !keepingLeft;
  }

  /** Whether the start keeps a left variant, which it can give up to another stream session. */
  boolean isKeepingLeftVariant() {
    return keepingLeft;
  }

  void startKeepingLeftVariant() {
    keepingLeft = true;
  }

  void stopKeepingLeftVariant() {
    keepingLeft = false;
  }

  /**
   * The variant that the server started under the upload budget, or that took its place. A switch
   * keeps it, and an initialization request may stop it (ADR 0089), until the player requests a
   * media segment of a variant that it does not play.
   */
  Optional<String> playlistPlaceHolder() {
    return Optional.ofNullable(playlistPlaceHolder);
  }

  /**
   * The variant that the server started under the upload budget, until the player requests its
   * first media segment, whichever variant that request names.
   */
  Optional<String> startedBeforeTheFirstMediaRequest() {
    return latest().isPresent() ? Optional.empty() : playlistPlaceHolder();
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
    playlistPlaceHolder = label;
  }

  boolean plays(String label) {
    return selection().flatMap(VariantSwitchState::playingLabel).filter(label::equals).isPresent();
  }

  // A request for the played variant can come from before the player read the playlist.
  boolean requested(SegmentRequest request) {
    if (!plays(request.variantLabel())) {
      playlistPlaceHolder = null;
    }

    var next =
        selection()
            .map(current -> current.requested(request))
            .orElseGet(() -> VariantSwitchState.firstRequest(request));
    state.set(next);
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
    stopKeepingLeftVariant();
    return true;
  }
}
