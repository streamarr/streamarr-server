package com.streamarr.server.services.library;

import static com.streamarr.server.fixtures.BitrateScanChunkFixture.SURROUND;
import static com.streamarr.server.fixtures.BitrateScanChunkFixture.flacChunk;
import static com.streamarr.server.fixtures.BitrateScanChunkFixture.flacStream;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.FlacMeasurement;
import com.streamarr.server.domain.streaming.FlacOutput;
import com.streamarr.server.domain.streaming.KeyframeIntervalCounts;
import com.streamarr.server.domain.streaming.MeasuredChunkStream;
import com.streamarr.server.domain.streaming.MeasuredChunkStream.PacketTimes;
import com.streamarr.server.domain.streaming.MeasuredStream;
import com.streamarr.server.domain.streaming.StreamMeasurementSource;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.domain.task.StoredBitrateScanChunk;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Bitrate Scan Assembly Tests")
class BitrateScanAssemblyTest {

  private static final int VIDEO = 0;
  private static final int AUDIO = 1;
  private static final FlacOutput STEREO =
      new FlacOutput(ChannelLayout.STEREO, new WrittenSamples(48_000, 16));

  @Test
  @DisplayName(
      "Should join each stream's chunks in interval order when the chunks tile every interval")
  void shouldJoinEachStreamsChunksInIntervalOrderWhenTheChunksTileEveryInterval() {
    var first =
        chunk(
            0,
            stream(VIDEO).build(),
            audio().packetTimes(Optional.of(new MeasuredChunkStream.PacketTimes(10, 900))).build());
    var second =
        chunk(
            2,
            stream(VIDEO, 700, 300)
                .packetTimes(Optional.of(new MeasuredChunkStream.PacketTimes(180_000, 360_000)))
                .build(),
            audio()
                .packetTimes(Optional.of(new MeasuredChunkStream.PacketTimes(950, 1_920)))
                .build());

    assertThat(BitrateScanAssembly.assemble(List.of(first, second), 4))
        .contains(
            new StreamMeasurements(
                StreamMeasurementSource.BITRATE_SCAN,
                List.of(
                    MeasuredStream.builder()
                        .streamIndex(VIDEO)
                        .measuredBytes(2_000 + 1_000)
                        .packetCount(4)
                        .timeBaseNumerator(1)
                        .timeBaseDenominator(90_000)
                        .measuredDuration(360_000)
                        .keyframeIntervalBytes(KeyframeIntervalCounts.of(1_200, 800, 700, 300))
                        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(1, 1, 1, 1))
                        .build(),
                    MeasuredStream.builder()
                        .streamIndex(AUDIO)
                        .measuredBytes(200)
                        .packetCount(4)
                        .timeBaseNumerator(1)
                        .timeBaseDenominator(1_000)
                        .measuredDuration(1_910)
                        .keyframeIntervalBytes(KeyframeIntervalCounts.of(50, 50, 50, 50))
                        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(1, 1, 1, 1))
                        .build())));
  }

  @Test
  @DisplayName(
      "Should measure no duration for a stream when no chunk holds a packet with known times")
  void shouldMeasureNoDurationForAStreamWhenNoChunkHoldsAPacketWithKnownTimes() {
    var chunks =
        List.of(
            chunk(0, audio().packetTimes(Optional.empty()).build()),
            chunk(2, audio().packetTimes(Optional.empty()).build()));

    assertThat(BitrateScanAssembly.assemble(chunks, 4))
        .hasValueSatisfying(
            measurement ->
                assertThat(measurement.streams().getFirst().measuredDuration()).isZero());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("disagreeingChunks")
  @DisplayName("Should assemble no measurement when the stored chunks disagree")
  void shouldAssembleNoMeasurementWhenTheStoredChunksDisagree(
      String disagreement, List<StoredBitrateScanChunk> chunks) {
    assertThat(BitrateScanAssembly.assemble(chunks, 4)).isEmpty();
  }

  private static Stream<Arguments> disagreeingChunks() {
    var video = stream(VIDEO).build();
    return Stream.of(
        arguments("no chunk", List.of()),
        arguments("a gap", List.of(chunk(0, video), chunk(3, video))),
        arguments("too few intervals", List.of(chunk(0, video))),
        arguments(
            "too many intervals",
            List.of(chunk(0, video), chunk(2, video), chunk(4, stream(VIDEO).build()))),
        arguments(
            "a stream missing from a later chunk",
            List.of(chunk(0, video, audio().build()), chunk(2, video))),
        arguments(
            "a stream only in a later chunk",
            List.of(chunk(0, video), chunk(2, video, audio().build()))),
        arguments(
            "another time base",
            List.of(chunk(0, video), chunk(2, stream(VIDEO).timeBaseDenominator(1_000).build()))),
        arguments(
            "another interval count",
            List.of(chunk(0, video), chunk(2, stream(VIDEO, 700, 300, 1).build()))));
  }

  @Test
  @DisplayName(
      "Should measure every requested FLAC output when chunks cover the file including an empty interval")
  void shouldMeasureEveryRequestedFlacOutputWhenChunksCoverTheFileIncludingAnEmptyInterval() {
    var first = flacChunk(0, flacStream(0).build(), stereo(0).build());
    var last = flacChunk(1, stereo(1).build(), emptyFlacStream());
    var expected = Map.of(AUDIO, SURROUND, 3, STEREO);

    var measured =
        BitrateScanAssembly.assembleFlac(List.of(first, last), 2, expected).orElseThrow();

    assertThat(measured.tracks())
        .extracting(FlacMeasurement.Track::output)
        .containsExactly(SURROUND, STEREO);
    var surround = measured.tracks().getFirst().frames();
    assertThat(surround.streamIndex()).isEqualTo(AUDIO);
    assertThat(surround.measuredBytes()).isEqualTo(120_000);
    assertThat(surround.packetCount()).isEqualTo(20);
    assertThat(surround.measuredDuration()).isEqualTo(48_000);
    assertThat(surround.keyframeIntervalBytes()).isEqualTo(KeyframeIntervalCounts.of(120_000, 0));
    assertThat(surround.keyframeIntervalPacketCounts()).isEqualTo(KeyframeIntervalCounts.of(20, 0));
    assertThat(measured.tracks().getLast().frames().measuredBytes()).isEqualTo(240_000);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("discontinuousSpans")
  @DisplayName(
      "Should reject every FLAC output when one track skips or repeats samples across chunks")
  void shouldRejectEveryFlacOutputWhenOneTrackSkipsOrRepeatsSamplesAcrossChunks(
      String ignoredName, PacketTimes secondSpan) {
    var first = flacChunk(0, flacPart(new PacketTimes(1_200, 49_200), 20), stereo(0).build());
    var second = flacChunk(1, stereo(1).build(), flacPart(secondSpan, 1));

    assertThat(
            BitrateScanAssembly.assembleFlac(
                List.of(first, second), 2, Map.of(AUDIO, SURROUND, 3, STEREO)))
        .isEmpty();
  }

  private static Stream<Arguments> discontinuousSpans() {
    return Stream.of(
        arguments(
            "second part repeats the end of a crossing frame", new PacketTimes(48_000, 49_200)),
        arguments("one sample overlaps", new PacketTimes(49_199, 50_400)),
        arguments("one sample is missing", new PacketTimes(49_201, 50_400)));
  }

  @Test
  @DisplayName(
      "Should reject FLAC when a track resumes after two empty chunks with missing samples")
  void shouldRejectFlacWhenATrackResumesAfterTwoEmptyChunksWithMissingSamples() {
    var chunks =
        List.of(
            flacChunk(0, flacPart(new PacketTimes(0, 58_368), 25)),
            flacChunk(1, emptyFlacStream()),
            flacChunk(2, emptyFlacStream()),
            flacChunk(3, flacPart(new PacketTimes(4_320_000, 4_322_400), 1)));

    assertThat(BitrateScanAssembly.assembleFlac(chunks, 4, Map.of(AUDIO, SURROUND))).isEmpty();
  }

  @Test
  @DisplayName("Should join crossing FLAC frames when matching streams change order across chunks")
  void shouldJoinCrossingFlacFramesWhenMatchingStreamsChangeOrderAcrossChunks() {
    var first = flacChunk(0, flacPart(new PacketTimes(1_200, 49_200), 20), stereo(0).build());
    var second = flacChunk(1, stereo(1).build(), flacPart(new PacketTimes(49_200, 50_400), 1));

    var result =
        BitrateScanAssembly.assembleFlac(
                List.of(first, second), 2, Map.of(AUDIO, SURROUND, 3, STEREO))
            .orElseThrow();

    var joined = result.tracks().getFirst().frames();
    assertThat(joined.measuredDuration()).isEqualTo(49_200);
    assertThat(joined.measuredBytes()).isEqualTo(126_000);
    assertThat(joined.keyframeIntervalPacketCounts()).isEqualTo(KeyframeIntervalCounts.of(20, 1));
    assertThat(result.tracks().getLast().frames().measuredDuration()).isEqualTo(96_000);
  }

  @Test
  @DisplayName(
      "Should keep empty FLAC intervals when a crossing frame covers the entire middle chunk")
  void shouldKeepEmptyFlacIntervalsWhenACrossingFrameCoversTheEntireMiddleChunk() {
    var chunks =
        List.of(
            flacChunk(0, emptyFlacStream()),
            flacChunk(1, flacPart(new PacketTimes(46_800, 49_200), 1)),
            flacChunk(2, emptyFlacStream()),
            flacChunk(3, flacPart(new PacketTimes(49_200, 50_400), 1)),
            flacChunk(4, emptyFlacStream()));

    var result = BitrateScanAssembly.assembleFlac(chunks, 5, Map.of(AUDIO, SURROUND)).orElseThrow();

    var joined = result.tracks().getFirst().frames();
    assertThat(joined.measuredDuration()).isEqualTo(3_600);
    assertThat(joined.keyframeIntervalPacketCounts())
        .isEqualTo(KeyframeIntervalCounts.of(0, 1, 0, 1, 0));
  }

  @Test
  @DisplayName("Should join the worker's offset audio grid when a shorter track has already ended")
  void shouldJoinTheWorkersOffsetAudioGridWhenAShorterTrackHasAlreadyEnded() {
    var first =
        flacChunk(
            0,
            flacPart(new PacketTimes(0, 58_368), 25),
            stereoPart(new PacketTimes(336, 1_440_336)));
    var next = flacChunk(1, stereoPart(new PacketTimes(1_440_336, 2_880_336)), emptyFlacStream());

    var result =
        BitrateScanAssembly.assembleFlac(
                List.of(first, next), 2, Map.of(AUDIO, SURROUND, 3, STEREO))
            .orElseThrow();

    assertThat(result.tracks().getFirst().frames().measuredDuration()).isEqualTo(58_368);
    var active = result.tracks().getLast().frames();
    assertThat(active.measuredDuration()).isEqualTo(2_880_000);
    assertThat(active.packetCount()).isEqualTo(1_200);
  }

  private static MeasuredChunkStream stereoPart(PacketTimes times) {
    return stereo(0)
        .packetTimes(Optional.of(times))
        .packetCount(600)
        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(600))
        .build();
  }

  private static MeasuredChunkStream flacPart(PacketTimes times, int frames) {
    var bytes = 6_000L * frames;
    return flacStream(0)
        .packetTimes(Optional.of(times))
        .packetCount(frames)
        .measuredBytes(bytes)
        .keyframeIntervalBytes(KeyframeIntervalCounts.of(bytes))
        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(frames))
        .build();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidFlacChunks")
  @DisplayName("Should leave FLAC unpublished when chunks disagree or leave a track without frames")
  void shouldLeaveFlacUnpublishedWhenChunksDisagreeOrLeaveATrackWithoutFrames(
      String ignoredName, List<StoredBitrateScanChunk> chunks) {
    assertThat(BitrateScanAssembly.assembleFlac(chunks, 2, Map.of(AUDIO, SURROUND))).isEmpty();
  }

  private static Stream<Arguments> invalidFlacChunks() {
    var first = flacChunk(0, flacStream(0).build());
    var last = flacChunk(1, flacStream(1).build());
    return Stream.of(
        arguments("no chunks", List.of()),
        arguments("gap", List.of(first, flacChunk(2, flacStream(2).build()))),
        arguments("overlap", List.of(first, first, last)),
        arguments("extra interval", List.of(first, last, flacChunk(2, flacStream(2).build()))),
        arguments(
            "extra track", List.of(first, flacChunk(1, flacStream(1).build(), stereo(1).build()))),
        arguments("missing track", List.of(first, flacChunk(1))),
        arguments(
            "duplicate track",
            List.of(first, flacChunk(1, flacStream(1).build(), flacStream(1).build()))),
        arguments(
            "another track", List.of(first, flacChunk(1, flacStream(1).streamIndex(3).build()))),
        arguments(
            "packet stream",
            List.of(first, flacChunk(1, flacStream(1).flacOutput(Optional.empty()).build()))),
        arguments(
            "another output",
            List.of(first, flacChunk(1, flacStream(1).flacOutput(Optional.of(STEREO)).build()))),
        arguments(
            "different time base",
            List.of(first, flacChunk(1, flacStream(1).timeBaseDenominator(44_100).build()))),
        arguments(
            "wrong frame counts",
            List.of(
                first,
                flacChunk(
                    1,
                    flacStream(1)
                        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(20, 0))
                        .build()))),
        arguments(
            "wrong byte total",
            List.of(first, flacChunk(1, flacStream(1).measuredBytes(1).build()))),
        arguments(
            "wrong frame total",
            List.of(first, flacChunk(1, flacStream(1).packetCount(1).build()))),
        arguments(
            "missing frame times",
            List.of(first, flacChunk(1, flacStream(1).packetTimes(Optional.empty()).build()))),
        arguments(
            "no usable frames",
            List.of(flacChunk(0, emptyFlacStream()), flacChunk(1, emptyFlacStream()))));
  }

  private static MeasuredChunkStream.MeasuredChunkStreamBuilder stereo(int interval) {
    return flacStream(interval).streamIndex(3).flacOutput(Optional.of(STEREO));
  }

  private static MeasuredChunkStream emptyFlacStream() {
    return flacStream(1)
        .measuredBytes(0)
        .packetCount(0)
        .packetTimes(Optional.empty())
        .keyframeIntervalBytes(KeyframeIntervalCounts.of(0))
        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(0))
        .build();
  }

  private static StoredBitrateScanChunk chunk(
      int firstKeyframeInterval, MeasuredChunkStream... streams) {
    return StoredBitrateScanChunk.builder()
        .firstKeyframeInterval(firstKeyframeInterval)
        .keyframeIntervalCount(2)
        .streams(List.of(streams))
        .build();
  }

  // Two keyframe intervals of 1,200 and 800 bytes from 0 to two seconds, one packet in each.
  private static MeasuredChunkStream.MeasuredChunkStreamBuilder stream(int index) {
    return stream(index, 1_200, 800)
        .packetTimes(Optional.of(new MeasuredChunkStream.PacketTimes(0, 180_000)));
  }

  private static MeasuredChunkStream.MeasuredChunkStreamBuilder stream(
      int index, long... intervalBytes) {
    var packets = new long[intervalBytes.length];
    Arrays.fill(packets, 1);
    return MeasuredChunkStream.builder()
        .streamIndex(index)
        .measuredBytes(Arrays.stream(intervalBytes).sum())
        .packetCount(packets.length)
        .timeBaseNumerator(1)
        .timeBaseDenominator(90_000)
        .packetTimes(Optional.empty())
        .keyframeIntervalBytes(KeyframeIntervalCounts.of(intervalBytes))
        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(packets));
  }

  private static MeasuredChunkStream.MeasuredChunkStreamBuilder audio() {
    return stream(AUDIO, 50, 50).timeBaseDenominator(1_000);
  }
}
