package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.services.streaming.remote.protocol.architecturefixture.ProtocolBackEdge;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;

public record RemoteSessionFixture(ProtocolBackEdge protocol) {
  public record VariantDependency(RemoteTranscodeExecutor executor) {}
}
