package com.streamarr.server.services.library;

/**
 * How one keyframe packet scan execution ends. {@code Deferred} waits for probe capacity without a
 * failure; {@code Failed} held a unit of capacity without a usable result.
 */
public sealed interface KeyframePacketScanResult {

  record Completed() implements KeyframePacketScanResult {}

  record Deferred() implements KeyframePacketScanResult {}

  record Failed() implements KeyframePacketScanResult {}
}
