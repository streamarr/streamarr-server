package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.streaming.SegmentRequest;
import java.util.Optional;
import lombok.NonNull;

record VariantSwitchState(
    @NonNull SegmentRequest latestRequest,
    long switchArrival,
    @NonNull Optional<String> playingLabel) {

  static VariantSwitchState firstRequest(SegmentRequest request) {
    return new VariantSwitchState(request, request.arrival(), Optional.empty());
  }

  String requestedLabel() {
    return latestRequest.variantLabel();
  }

  /** The player last received a segment of the variant and now requests another one (ADR 0089). */
  boolean isLeft(String variantLabel) {
    return !requestedLabel().equals(variantLabel)
        && playingLabel.filter(variantLabel::equals).isPresent();
  }

  boolean startsSwitch() {
    return latestRequest.arrival() == switchArrival;
  }

  VariantSwitchState requested(SegmentRequest request) {
    var sameVariant = requestedLabel().equals(request.variantLabel());
    return new VariantSwitchState(
        request, sameVariant ? switchArrival : request.arrival(), playingLabel);
  }

  Optional<VariantSwitchState> delivered(SegmentRequest delivery) {
    // A held request from an abandoned switch can deliver after a switch back to its label.
    if (!requestedLabel().equals(delivery.variantLabel()) || delivery.arrival() < switchArrival) {
      return Optional.empty();
    }

    return Optional.of(
        new VariantSwitchState(latestRequest, switchArrival, Optional.of(delivery.variantLabel())));
  }
}
