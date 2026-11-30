package com.streamarr.server.fixtures;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HexFormat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Synthetic Bitstream Tests")
class SyntheticBitstreamsTest {

  // ITU-T H.265 table 7-1: a VPS (type 32), SPS (33) and PPS (34), each behind its 2-byte header.
  private static final String VPS = "40010C01";
  private static final String SPS = "42010101";
  private static final String PPS = "4401C172";
  private static final String IDR_SLICE = "2601AF";
  private static final String PREFIX_SEI = "4E01050180";

  @Test
  @DisplayName(
      "Should read each parameter set once in stream order when the stream repeats them in front"
          + " of each keyframe")
  void shouldReadEachParameterSetOnceInStreamOrderWhenTheStreamRepeatsThemInFrontOfEachKeyframe() {
    var stream = annexB(VPS, SPS, PPS, PREFIX_SEI, IDR_SLICE, VPS, SPS, PPS, IDR_SLICE);

    assertThat(SyntheticBitstreams.hevcParameterSetsOf(stream)).containsExactly(VPS, SPS, PPS);
  }

  @Test
  @DisplayName(
      "Should keep both parameter sets when a later parameter set of the same type differs in its"
          + " bytes")
  void shouldKeepBothParameterSetsWhenALaterParameterSetOfTheSameTypeDiffersInItsBytes() {
    var changedSps = "42010102";
    var stream = annexB(VPS, SPS, PPS, IDR_SLICE, changedSps, IDR_SLICE);

    assertThat(SyntheticBitstreams.hevcParameterSetsOf(stream))
        .containsExactly(VPS, SPS, PPS, changedSps);
  }

  @Test
  @DisplayName("Should read no parameter set when the stream holds only slices and SEI messages")
  void shouldReadNoParameterSetWhenTheStreamHoldsOnlySlicesAndSeiMessages() {
    assertThat(SyntheticBitstreams.hevcParameterSetsOf(annexB(PREFIX_SEI, IDR_SLICE))).isEmpty();
  }

  // Each NAL unit behind a 4-byte start code.
  private static byte[] annexB(String... unitsHex) {
    var stream = new StringBuilder();
    for (var unit : unitsHex) {
      stream.append("00000001").append(unit);
    }

    return HexFormat.of().parseHex(stream);
  }
}
