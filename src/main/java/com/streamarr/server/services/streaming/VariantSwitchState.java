package com.streamarr.server.services.streaming;

import java.util.Optional;
import lombok.NonNull;

record VariantSwitchState(
    @NonNull SegmentRequest latestRequest,
    long visitArrival,
    @NonNull Optional<String> playingLabel) {

  static VariantSwitchState firstRequest(SegmentRequest request) {
    return new VariantSwitchState(request, request.arrival(), Optional.empty());
  }

  String requestedLabel() {
    return latestRequest.variantLabel();
  }

  boolean startsVisit() {
    return latestRequest.arrival() == visitArrival;
  }

  VariantSwitchState requested(SegmentRequest request) {
    var sameVariant = requestedLabel().equals(request.variantLabel());
    return new VariantSwitchState(
        request, sameVariant ? visitArrival : request.arrival(), playingLabel);
  }

  Optional<VariantSwitchState> delivered(SegmentRequest delivery) {
    // A held request from an abandoned visit can deliver after a switch back to its label.
    if (!requestedLabel().equals(delivery.variantLabel()) || delivery.arrival() < visitArrival) {
      return Optional.empty();
    }

    return Optional.of(
        new VariantSwitchState(latestRequest, visitArrival, Optional.of(delivery.variantLabel())));
  }
}
