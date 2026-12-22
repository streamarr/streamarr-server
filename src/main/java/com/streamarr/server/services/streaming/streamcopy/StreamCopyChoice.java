package com.streamarr.server.services.streaming.streamcopy;

import com.streamarr.server.domain.streaming.DecisionReason;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;

/**
 * Which stream copy of a source's video would work, or why none would. A session that uses it still
 * needs a worker that delivers it and segments within the segment cap.
 */
public sealed interface StreamCopyChoice {

  /**
   * A copy that a capability entry accepts. {@code reasons} names what that entry refused in the
   * better plans, and HDR10+ stripped beside Dolby Vision. It can be empty for a plan that strips
   * something, so read what a plan strips from {@link CopyPlan#bitstreamRewrites}.
   */
  record Accepted(@NonNull CopyPlan plan, @NonNull List<DecisionReason> reasons)
      implements StreamCopyChoice {

    public Accepted {
      reasons = List.copyOf(reasons);
    }
  }

  /**
   * No copy, and why. {@code refusalForMetric} is what the stream copy refusal metric counts if a
   * session's own decision makes the refusal. A preview gets it too and counts nothing. Empty for a
   * refusal that the metric leaves out.
   */
  record Refused(
      @NonNull List<DecisionReason> reasons, @NonNull Optional<StreamCopyRefusal> refusalForMetric)
      implements StreamCopyChoice {

    public Refused {
      reasons = List.copyOf(reasons);
    }

    static Refused because(DecisionReason reason) {
      return uncounted(List.of(reason));
    }

    static Refused uncounted(List<DecisionReason> reasons) {
      return new Refused(reasons, Optional.empty());
    }

    static Refused forMetric(StreamCopyRefusal refusal) {
      return new Refused(List.of(refusal.reason()), Optional.of(refusal));
    }
  }
}
