package com.streamarr.server.services.streaming.decision;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.VideoRange;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Software Continuation Tests")
class SoftwareContinuationTest {

  // ADR 0100: the continuation keeps the failed encode's range and bit depth. Only a 10-bit SDR
  // encode may drop to 8 bits, because its range stays SDR.
  @ParameterizedTest(name = "{0} continues in {1}: {2}")
  @MethodSource("continuations")
  @DisplayName(
      "Should allow only the failed format, or 8-bit SDR after a 10-bit SDR encode, when a hardware"
          + " encode continues in software")
  void
      shouldAllowOnlyTheFailedFormatOr8BitSdrAfterA10BitSdrEncodeWhenAHardwareEncodeContinuesInSoftware(
          EncodeFormat failed, EncodeFormat candidate, boolean allowed) {
    var continuation = new SoftwareContinuation("hevc", failed);

    assertThat(continuation.mayEncode(candidate)).isEqualTo(allowed);
  }

  static Stream<Arguments> continuations() {
    var pq = Named.of("PQ", EncodeFormat.hdr(VideoRange.PQ));
    var hlg = Named.of("HLG", EncodeFormat.hdr(VideoRange.HLG));
    var tenBitSdr = Named.of("10-bit SDR", EncodeFormat.SDR_10_BIT);
    var eightBitSdr = Named.of("8-bit SDR", EncodeFormat.SDR_8_BIT);
    return Stream.of(
        Arguments.of(pq, pq, true),
        Arguments.of(pq, tenBitSdr, false),
        Arguments.of(pq, eightBitSdr, false),
        Arguments.of(hlg, hlg, true),
        Arguments.of(hlg, pq, false),
        Arguments.of(tenBitSdr, tenBitSdr, true),
        Arguments.of(tenBitSdr, eightBitSdr, true),
        Arguments.of(tenBitSdr, pq, false),
        Arguments.of(eightBitSdr, eightBitSdr, true),
        Arguments.of(eightBitSdr, tenBitSdr, false));
  }
}
