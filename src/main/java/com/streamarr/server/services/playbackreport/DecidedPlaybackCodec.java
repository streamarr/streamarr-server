package com.streamarr.server.services.playbackreport;

import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.playback.v1.DecidedPlaybackProto;
import com.streamarr.server.domain.playbackreport.DecidedPlaybackMessage;
import com.streamarr.server.services.streaming.playbacksession.DecidedPlayback;
import com.streamarr.server.services.streaming.playbacksession.DecidedPlaybackMessages;

/** Encodes what the server decided for a playback session as a report stores it, and back. */
final class DecidedPlaybackCodec {

  private DecidedPlaybackCodec() {}

  static DecidedPlaybackMessage encode(DecidedPlayback decided) {
    return new DecidedPlaybackMessage(DecidedPlaybackMessages.toMessage(decided).toByteArray());
  }

  static DecidedPlayback decode(DecidedPlaybackMessage stored) {
    try {
      return DecidedPlaybackMessages.fromMessage(
          DecidedPlaybackProto.DecidedPlayback.parseFrom(stored.encoded()));
    } catch (InvalidProtocolBufferException e) {
      throw new IllegalStateException("A playback report's stored decisions are unreadable.", e);
    }
  }
}
