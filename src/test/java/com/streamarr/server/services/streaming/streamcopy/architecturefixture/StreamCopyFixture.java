package com.streamarr.server.services.streaming.streamcopy.architecturefixture;

import com.streamarr.server.services.streaming.decision.architecturefixture.DecisionFixture;
import com.streamarr.server.services.streaming.events.StreamingEventFixture.RemoteDependency;

public final class StreamCopyFixture {

  private StreamCopyFixture() {}

  public record ThroughEvent(RemoteDependency event) {}

  public record ReverseDependency(DecisionFixture decision) {}
}
