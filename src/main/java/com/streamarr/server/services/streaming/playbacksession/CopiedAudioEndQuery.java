package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.StreamingService;
import java.time.Duration;
import java.util.Optional;
import lombok.NonNull;

/** The question {@link StreamingService#copiedAudioEnd} about a stream session to start. */
record CopiedAudioEndQuery(
    @NonNull CreateStreamSessionCommand command,
    @NonNull MediaProbe source,
    @NonNull Optional<StreamInfo> subtitle) {

  Optional<Duration> askedOf(StreamingService streamingService) {
    return streamingService.copiedAudioEnd(command, source, subtitle);
  }
}
