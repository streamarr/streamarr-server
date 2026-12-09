package com.streamarr.server.domain.streaming;

import java.util.List;
import lombok.NonNull;

/**
 * What one video capability entry, at {@code entryPosition} from 0, refused of a delivery the
 * decision checked (#396): each refused check in the entry's order, none when it accepted.
 */
public record VideoCapabilityEntryRefusal(
    @NonNull CapabilityEntryDelivery delivery,
    int entryPosition,
    @NonNull List<DecisionReason> reasons) {

  public VideoCapabilityEntryRefusal {
    reasons = List.copyOf(reasons);
  }
}
