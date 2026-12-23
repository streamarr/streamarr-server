package com.streamarr.server.services.streaming.segment.architecturefixture;

import com.streamarr.server.services.streaming.decision.architecturefixture.DecisionFixture;
import com.streamarr.server.services.streaming.events.StreamingEventFixture.RemoteDependency;

public final class SegmentFixture {

  private SegmentFixture() {}

  public record ThroughEvent(RemoteDependency event) {}

  public record ReverseDependency(DecisionFixture decision) {}
}
