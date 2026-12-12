package com.streamarr.server.services.streaming.events;

import com.streamarr.server.services.streaming.ExecutionTargetId;
import com.streamarr.server.services.streaming.remote.architecturefixture.AllowedWorkerProtocolFixture;

public record StreamingEventFixture(ExecutionTargetId executionTarget) {
  public record RemoteDependency(AllowedWorkerProtocolFixture remote) {}
}
