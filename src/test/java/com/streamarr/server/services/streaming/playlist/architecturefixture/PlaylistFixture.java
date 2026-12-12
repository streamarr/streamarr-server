package com.streamarr.server.services.streaming.playlist.architecturefixture;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.services.streaming.decision.architecturefixture.DecisionFixture;
import com.streamarr.server.services.streaming.events.StreamingEventFixture.RemoteDependency;

public record PlaylistFixture(EncodeFormat format) {

  public record ThroughEvent(RemoteDependency event) {}

  public record ReverseDependency(DecisionFixture decision) {}
}
