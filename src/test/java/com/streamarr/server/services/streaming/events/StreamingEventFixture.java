package com.streamarr.server.services.streaming.events;

import com.streamarr.server.services.streaming.RootStreamingValueFixture;
import com.streamarr.server.services.streaming.remote.architecturefixture.AllowedWorkerProtocolFixture;

public record StreamingEventFixture(RootStreamingValueFixture value) {
  public record RemoteDependency(AllowedWorkerProtocolFixture remote) {}
}
