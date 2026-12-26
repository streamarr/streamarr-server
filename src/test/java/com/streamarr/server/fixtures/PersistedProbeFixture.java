package com.streamarr.server.fixtures;

import com.streamarr.server.domain.media.PersistedProbeOutcome;
import com.streamarr.server.domain.media.PersistedProbeOutcome.PersistedProbeOutcomeBuilder;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import java.time.Instant;
import java.util.List;
import lombok.experimental.UtilityClass;

@UtilityClass
public class PersistedProbeFixture {

  /** A current outcome without streams, of a 1000-byte source file. */
  public static PersistedProbeOutcomeBuilder storedOutcomeBuilder() {
    return PersistedProbeOutcome.builder()
        .snapshot(new SourceFileSnapshot(1000, Instant.EPOCH))
        .probeVersion(ProbeVersion.CURRENT)
        .outcome(successOf(ProbeContainer.builder().build()));
  }

  public static ProbeOutcome.Success successOf(ProbeContainer container, StreamInfo... streams) {
    return new ProbeOutcome.Success(
        container, List.of(streams), new KeyframeKnowledge.NotReported());
  }
}
