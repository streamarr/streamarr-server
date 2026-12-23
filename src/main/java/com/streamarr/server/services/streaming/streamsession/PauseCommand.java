package com.streamarr.server.services.streaming.streamsession;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Locale;
import lombok.NonNull;

/** The commands that pause job attempts on their worker, or end their pauses (ADR 0099). */
enum PauseCommand {
  YIELD_TO_SEEK,
  HOLD_BACK;

  private static final String SEND_METRIC = "streamarr.streaming.pause_command_send";

  Timer sendTimer(@NonNull MeterRegistry meterRegistry) {
    return Timer.builder(SEND_METRIC)
        .description(
            "How long the server tried to send a command that pauses or resumes job attempts")
        .tag("command", name().toLowerCase(Locale.ROOT))
        .register(meterRegistry);
  }
}
