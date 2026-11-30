package com.streamarr.server.services.streaming.conformance;

import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.fixtures.ConformanceClient;
import java.util.List;
import java.util.Map;
import lombok.Builder;
import lombok.NonNull;

/**
 * One row of the Dolby Vision conformance matrix: a source that the test constructs as a stored
 * probe outcome, the output that streamarr/streamarr-server#399 expects for each client, and the
 * sample checks that read constructed media of each kind of output. {@code plumbingOnly} marks a
 * constructed sample whose RPUs check the plumbing and not the colours.
 */
@Builder
record ConformanceRow(
    @NonNull String title,
    @NonNull String construction,
    @NonNull MediaProbe source,
    @NonNull Expectations expected,
    @NonNull Map<OutputKind, List<SampleCheck>> sampleChecks,
    boolean plumbingOnly) {

  @Override
  public String toString() {
    return title;
  }

  /** The output that the epic's rules name for each of the six clients. */
  @Builder
  record Expectations(
      @NonNull ExpectedOutput tvos,
      @NonNull ExpectedOutput ios,
      @NonNull ExpectedOutput safari,
      @NonNull ExpectedOutput chromium,
      @NonNull ExpectedOutput firefox,
      @NonNull ExpectedOutput media3) {

    ExpectedOutput of(ConformanceClient client) {
      return switch (client) {
        case TVOS -> tvos;
        case IOS -> ios;
        case SAFARI -> safari;
        case CHROMIUM -> chromium;
        case FIREFOX -> firefox;
        case MEDIA3 -> media3;
      };
    }
  }
}
