package com.streamarr.server.services.streaming.streamcopy;

import com.streamarr.server.domain.streaming.DecisionReason;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;

/** Whether the server may stream copy a source's video, and how or why not. */
public sealed interface StreamCopyChoice {

  /** A copy under the plan. {@code leftOut} names what the plan strips from the source, and why. */
  record Accepted(@NonNull CopyPlan plan, @NonNull List<DecisionReason> leftOut)
      implements StreamCopyChoice {

    public Accepted {
      leftOut = List.copyOf(leftOut);
    }
  }

  /**
   * No copy, and why. {@code counted} is the refusal that the stream copy refusal metric counts
   * when a session's own decision makes it, empty for a refusal that the metric leaves out.
   */
  record Refused(
      @NonNull List<DecisionReason> reasons, @NonNull Optional<StreamCopyRefusal> counted)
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

    static Refused counted(StreamCopyRefusal refusal) {
      return new Refused(List.of(refusal.reason()), Optional.of(refusal));
    }
  }
}
