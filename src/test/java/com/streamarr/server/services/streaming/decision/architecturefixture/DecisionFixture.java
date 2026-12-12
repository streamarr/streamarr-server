package com.streamarr.server.services.streaming.decision.architecturefixture;

import com.streamarr.server.services.streaming.events.StreamingEventFixture.RemoteDependency;
import com.streamarr.server.services.streaming.playlist.architecturefixture.PlaylistFixture;

public record DecisionFixture(PlaylistFixture playlist) {

  public record ThroughEvent(RemoteDependency event) {}
}
