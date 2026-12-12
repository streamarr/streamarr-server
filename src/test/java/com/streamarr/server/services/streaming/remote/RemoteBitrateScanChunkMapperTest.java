package com.streamarr.server.services.streaming.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.streamarr.server.domain.streaming.BitrateScanChunkOutcome;
import com.streamarr.server.domain.streaming.BitrateScanChunkRequest;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.FlacOutput;
import com.streamarr.server.domain.streaming.KeyframeIntervalCounts;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.MeasuredChunkStream;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.exceptions.ProbeContractViolationException;
import com.streamarr.server.exceptions.ProbeWorkersBusyException;
import com.streamarr.transcode.v1.AudioChannelLayout;
import com.streamarr.transcode.v1.BitrateScanChunk;
import com.streamarr.transcode.v1.BitrateScanChunkResult;
import com.streamarr.transcode.v1.BitrateScanChunkStream;
import com.streamarr.transcode.v1.BitrateScanChunkStreams;
import com.streamarr.transcode.v1.BitrateScanCopyChangesPackets;
import com.streamarr.transcode.v1.BitrateScanFlacUnavailable;
import com.streamarr.transcode.v1.FlacEncodeOutput;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeFailure;
import com.streamarr.transcode.v1.ProbeMediaInfo;
import com.streamarr.transcode.v1.StreamMeasurementIntervals;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Remote Bitrate Scan Chunk Mapper Tests")
class RemoteBitrateScanChunkMapperTest {

  private static final int VIDEO = 0;
  private static final int AUDIO = 1;
  private static final FlacOutput SURROUND =
      new FlacOutput(ChannelLayout.SEVEN_POINT_ONE, new WrittenSamples(48_000, 24));
  private static final FlacEncodeOutput SURROUND_OUTPUT =
      FlacEncodeOutput.newBuilder()
          .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE)
          .setBitDepth(24)
          .setSampleRateHz(48_000)
          .build();

  private final RemoteBitrateScanChunkMapper mapper = new RemoteBitrateScanChunkMapper();

  @Test
  @DisplayName(
      "Should send the first chunk's keyframes delta-coded and no end times when it is also the"
          + " last chunk")
  void shouldSendTheFirstChunksKeyframesDeltaCodedAndNoEndTimesWhenItIsAlsoTheLastChunk() {
    var request =
        chunkRequest()
            .timeBaseDenominator(1_000)
            .keyframes(
                List.of(
                    new KeyframePosition(-80, -120),
                    new KeyframePosition(1_960, 1_920),
                    new KeyframePosition(4_000, 3_960)))
            .build();

    assertThat(mapper.chunk(request))
        .isEqualTo(
            BitrateScanChunk.newBuilder()
                .setMeasurementVersion(2)
                .setChosenVideoStreamIndex(VIDEO)
                .addAllMeasuredStreamIndexes(List.of(VIDEO, AUDIO))
                .setTimeBaseNumerator(1)
                .setTimeBaseDenominator(1_000)
                .addAllPresentationTimeDeltas(List.of(-80L, 2_040L, 2_040L))
                .addAllDecodeTimeDeltas(List.of(-120L, 2_040L, 2_040L))
                .setFirstChunk(true)
                .build());
  }

  @Test
  @DisplayName(
      "Should report a stream without packets with no packet times when the chunk holds none of"
          + " its packets")
  void shouldReportAStreamWithoutPacketsWithNoPacketTimesWhenTheChunkHoldsNoneOfItsPackets() {
    var silentAudio =
        BitrateScanChunkStream.newBuilder()
            .setStreamIndex(AUDIO)
            .setTimeBaseNumerator(1)
            .setTimeBaseDenominator(48_000);

    var outcome =
        mapper.map(
            chunk(),
            report(
                measured(video(), silentAudio),
                List.of(intervals(VIDEO, 600, 400), intervals(AUDIO, 0, 0))));

    assertThat(outcome)
        .isEqualTo(
            new BitrateScanChunkOutcome.Measured(
                List.of(
                    MeasuredChunkStream.builder()
                        .streamIndex(VIDEO)
                        .measuredBytes(1_000)
                        .packetCount(2)
                        .timeBaseNumerator(1)
                        .timeBaseDenominator(90_000)
                        .packetTimes(Optional.of(new MeasuredChunkStream.PacketTimes(0, 180_000)))
                        .keyframeIntervalBytes(KeyframeIntervalCounts.of(600, 400))
                        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(1, 1))
                        .build(),
                    MeasuredChunkStream.builder()
                        .streamIndex(AUDIO)
                        .timeBaseNumerator(1)
                        .timeBaseDenominator(48_000)
                        .packetTimes(Optional.empty())
                        .keyframeIntervalBytes(KeyframeIntervalCounts.of(0, 0))
                        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(0, 0))
                        .build())));
  }

  @Test
  @DisplayName(
      "Should report the stream that a copy changes without parts when the worker finds one")
  void shouldReportTheStreamThatACopyChangesWithoutPartsWhenTheWorkerFindsOne() {
    var result =
        BitrateScanChunkResult.newBuilder()
            .setCopyChangesPackets(BitrateScanCopyChangesPackets.newBuilder().setStreamIndex(AUDIO))
            .build();

    assertThat(mapper.map(chunk(), report(result, List.of())))
        .isEqualTo(new BitrateScanChunkOutcome.CopyChangesPackets(AUDIO));
  }

  @Test
  @DisplayName("Should report a media error when the worker cannot read the chunk to its end")
  void shouldReportAMediaErrorWhenTheWorkerCannotReadTheChunkToItsEnd() {
    var report =
        report(
            ProbeAttemptResult.newBuilder().setFailure(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA));

    assertThat(mapper.map(chunk(), report))
        .isEqualTo(new BitrateScanChunkOutcome.MediaError(ProbeError.INVALID_MEDIA));
  }

  @Test
  @DisplayName(
      "Should leave the chunk waiting for a worker when the worker had no free unit for it")
  void shouldLeaveTheChunkWaitingForAWorkerWhenTheWorkerHadNoFreeUnitForIt() {
    var report =
        report(
            ProbeAttemptResult.newBuilder()
                .setFailure(ProbeFailure.PROBE_FAILURE_NO_FREE_CAPACITY));
    var chunk = chunk();

    assertThatThrownBy(() -> mapper.map(chunk, report))
        .isInstanceOf(ProbeWorkersBusyException.class);
  }

  @ParameterizedTest(name = "audio first presentation time {0}/48000 s")
  @ValueSource(longs = {48_000, 95_999})
  @DisplayName(
      "Should accept audio that starts inside a middle chunk when its first presentation time lies"
          + " in the chunk's presentation range")
  void shouldAcceptAudioThatStartsInsideAMiddleChunkWhenItsFirstTimeLiesInTheChunk(
      long firstPresentationTime) {
    var outcome =
        mapper.map(middleChunk(), report(audioStartingAt(firstPresentationTime), audioParts()));

    assertThat(outcome).isInstanceOf(BitrateScanChunkOutcome.Measured.class);
  }

  @ParameterizedTest(name = "audio first presentation time {0}/48000 s")
  @ValueSource(longs = {47_999, 96_000})
  @DisplayName(
      "Should fail a middle chunk as a contract violation when its audio starts before the chunk's"
          + " first keyframe or at its end")
  void shouldFailAMiddleChunkWhenItsAudioStartsBeforeItsFirstKeyframeOrAtItsEnd(
      long firstPresentationTime) {
    var chunk = middleChunk();
    var report = report(audioStartingAt(firstPresentationTime), audioParts());

    assertThatThrownBy(() -> mapper.map(chunk, report))
        .isInstanceOf(ProbeContractViolationException.class)
        .hasMessage("Worker bitrate scan chunk audio starts outside the chunk");
  }

  // Video keyframes at 1 s and 1.5 s, and the next chunk's first keyframe at 2 s.
  private static BitrateScanChunkRequest middleChunk() {
    return chunkRequest()
        .keyframes(
            List.of(new KeyframePosition(90_000, 90_000), new KeyframePosition(135_000, 135_000)))
        .end(Optional.of(new KeyframePosition(180_000, 180_000)))
        .firstChunk(false)
        .build();
  }

  private static BitrateScanChunkResult audioStartingAt(long firstPresentationTime) {
    return measured(
        video().setFirstPresentationTime(90_000),
        audio()
            .setFirstPresentationTime(firstPresentationTime)
            .setEndTime(firstPresentationTime + 1_024));
  }

  private static List<StreamMeasurementIntervals> audioParts() {
    return List.of(intervals(VIDEO, 600, 400), intervals(AUDIO, 30, 70));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("contractBreakingReports")
  @DisplayName("Should fail the chunk as a contract violation when the worker's reply breaks it")
  void shouldFailTheChunkAsAContractViolationWhenTheWorkersReplyBreaksIt(
      String ignoredName, ProbeAttemptReport report) {
    var chunk = chunk();

    assertThatThrownBy(() -> mapper.map(chunk, report))
        .isInstanceOf(ProbeContractViolationException.class);
  }

  private static Stream<Arguments> contractBreakingReports() {
    var bothParts = List.of(intervals(VIDEO, 600, 400), intervals(AUDIO, 30, 70));
    return Stream.of(
        arguments(
            "a probe result",
            report(ProbeAttemptResult.newBuilder().setMedia(ProbeMediaInfo.newBuilder()))),
        arguments("no outcome", report(ProbeAttemptResult.newBuilder())),
        arguments("no result", report(BitrateScanChunkResult.getDefaultInstance(), List.of())),
        arguments(
            "a copy change in a stream it was not asked to measure",
            report(
                BitrateScanChunkResult.newBuilder()
                    .setCopyChangesPackets(
                        BitrateScanCopyChangesPackets.newBuilder().setStreamIndex(7))
                    .build(),
                List.of())),
        arguments(
            "a stream it was not asked to measure",
            report(
                measured(video(), audio(), audio().setStreamIndex(7)),
                List.of(
                    intervals(VIDEO, 600, 400), intervals(AUDIO, 30, 70), intervals(7, 30, 70)))),
        arguments("one stream twice", report(measured(video(), audio(), audio()), bothParts)),
        arguments(
            "a requested stream left out",
            report(measured(video()), List.of(intervals(VIDEO, 600, 400)))),
        arguments(
            "parts for a stream it did not measure",
            report(
                measured(video(), audio()),
                List.of(
                    intervals(VIDEO, 600, 400), intervals(AUDIO, 30, 70), intervals(7, 30, 70)))),
        arguments(
            "fewer intervals than keyframes",
            report(
                measured(video().setMeasuredBytes(600).setPacketCount(1), audio()),
                List.of(intervals(VIDEO, 600), intervals(AUDIO, 30, 70)))),
        arguments(
            "no parts for a measured stream",
            report(measured(video(), audio()), List.of(intervals(VIDEO, 600, 400)))),
        arguments(
            "bytes that differ from the intervals' sum",
            report(measured(video().setMeasuredBytes(999), audio()), bothParts)),
        arguments(
            "packets that differ from the intervals' sum",
            report(measured(video().setPacketCount(3), audio()), bothParts)),
        arguments(
            "bytes beyond the signed 64-bit range",
            report(measured(video().setMeasuredBytes(-1), audio()), bothParts)),
        arguments(
            "a time base that is not positive",
            report(measured(video().setTimeBaseNumerator(0), audio()), bothParts)),
        arguments(
            "a first presentation time without an end",
            report(measured(video().clearEndTime(), audio()), bothParts)),
        arguments(
            "no times for a stream with packets",
            report(
                measured(video().clearFirstPresentationTime().clearEndTime(), audio()), bothParts)),
        arguments(
            "times for a stream without packets",
            report(
                measured(video(), audio().setMeasuredBytes(0).setPacketCount(0)),
                List.of(intervals(VIDEO, 600, 400), intervals(AUDIO, 0, 0)))),
        arguments(
            "a keyframe interval without a packet of the chosen video stream",
            report(
                measured(video().setPacketCount(1), audio()),
                List.of(intervals(VIDEO, 1_000, 0), intervals(AUDIO, 30, 70)))),
        arguments(
            "an end before the first presentation time",
            report(measured(video().setEndTime(-1), audio()), bothParts)));
  }

  @Test
  @DisplayName("Should keep packet chunk bytes compatible when no FLAC outputs are requested")
  void shouldKeepPacketChunkBytesCompatibleWhenNoFlacOutputsAreRequested() {
    // Version 2 with streams 0 and 1, time base 1/90000 and two keyframes one second apart.
    var packetChunk =
        HexFormat.of().parseHex("08021a02000120012890bf05320400a0fe0a3a0400a0fe0a5001");

    assertThat(mapper.chunk(chunk()).toByteArray()).isEqualTo(packetChunk);
  }

  @Test
  @DisplayName(
      "Should carry the output and frame counts by source stream when a worker measures FLAC")
  void shouldCarryTheOutputAndFrameCountsBySourceStreamWhenAWorkerMeasuresFlac()
      throws IOException {
    var stereo = new FlacOutput(ChannelLayout.STEREO, new WrittenSamples(44_100, 16));
    var request = flacRequest().flacOutput(5, stereo).build();
    var stereoOutput =
        FlacEncodeOutput.newBuilder()
            .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO)
            .setSampleRateHz(44_100)
            .setBitDepth(16)
            .build();

    var chunk = BitrateScanChunk.parseFrom(mapper.chunk(request).toByteArray());

    assertThat(chunk.getMeasurementVersion()).isEqualTo(3);
    assertThat(chunk.getMeasuredStreamIndexesList()).isEmpty();
    assertThat(chunk.getFlacOutputsByStreamIndexMap())
        .containsExactlyInAnyOrderEntriesOf(Map.of(AUDIO, SURROUND_OUTPUT, 5, stereoOutput));
    var noFrames =
        BitrateScanChunkStream.newBuilder()
            .setStreamIndex(5)
            .setFlacOutput(stereoOutput)
            .setTimeBaseNumerator(1)
            .setTimeBaseDenominator(44_100);
    var report =
        report(
            measured(flacStream(), noFrames),
            List.of(intervals(5, 0, 0), intervals(AUDIO, 42, 58)));

    assertThat(mapper.map(request, ProbeAttemptReport.parseFrom(report.toByteArray())))
        .isEqualTo(
            new BitrateScanChunkOutcome.Measured(
                List.of(
                    MeasuredChunkStream.builder()
                        .streamIndex(AUDIO)
                        .flacOutput(Optional.of(SURROUND))
                        .measuredBytes(100)
                        .packetCount(2)
                        .timeBaseNumerator(1)
                        .timeBaseDenominator(48_000)
                        .packetTimes(Optional.of(new MeasuredChunkStream.PacketTimes(0, 50_400)))
                        .keyframeIntervalBytes(KeyframeIntervalCounts.of(42, 58))
                        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(1, 1))
                        .build(),
                    MeasuredChunkStream.builder()
                        .streamIndex(5)
                        .flacOutput(Optional.of(stereo))
                        .timeBaseNumerator(1)
                        .timeBaseDenominator(44_100)
                        .packetTimes(Optional.empty())
                        .keyframeIntervalBytes(KeyframeIntervalCounts.of(0, 0))
                        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(0, 0))
                        .build())));
  }

  @ParameterizedTest(name = "{0} frames")
  @ValueSource(ints = {1, 2})
  @DisplayName("Should accept a FLAC interval when its payload reaches the largest frame limit")
  void shouldAcceptAFlacIntervalWhenItsPayloadReachesTheLargestFrameLimit(int frames) {
    var report = stereoFrames(frames, frames * 9_924);

    assertThat(mapper.map(stereoRequest(), report))
        .isInstanceOf(BitrateScanChunkOutcome.Measured.class);
  }

  @ParameterizedTest(name = "{0} frames")
  @ValueSource(ints = {1, 2})
  @DisplayName(
      "Should reject a FLAC interval when its payload exceeds the largest frame limit by one byte")
  void shouldRejectAFlacIntervalWhenItsPayloadExceedsTheLargestFrameLimitByOneByte(int frames) {
    var request = stereoRequest();
    var report = stereoFrames(frames, frames * 9_924 + 1);

    assertThatThrownBy(() -> mapper.map(request, report))
        .isInstanceOf(ProbeContractViolationException.class);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("smallestFlacIntervals")
  @DisplayName("Should accept a FLAC interval when its payload reaches the minimum frame size")
  void shouldAcceptAFlacIntervalWhenItsPayloadReachesTheMinimumFrameSize(
      String ignoredName, BitrateScanChunkRequest request, ProbeAttemptReport report) {
    assertThat(mapper.map(request, report)).isInstanceOf(BitrateScanChunkOutcome.Measured.class);
  }

  private static Stream<Arguments> smallestFlacIntervals() {
    return Stream.of(
        arguments("one stereo frame", stereoRequest(), stereoFrames(1, 14)),
        arguments("twenty stereo frames", stereoRequest(), stereoFrames(20, 280)),
        arguments("one 7.1 frame", flacRequest().build(), surroundFrame(40)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("undersizedFlacIntervals")
  @DisplayName("Should reject a FLAC interval when its payload cannot hold the reported frames")
  void shouldRejectAFlacIntervalWhenItsPayloadCannotHoldTheReportedFrames(
      String ignoredName, BitrateScanChunkRequest request, ProbeAttemptReport report) {
    assertThatThrownBy(() -> mapper.map(request, report))
        .isInstanceOf(ProbeContractViolationException.class);
  }

  private static Stream<Arguments> undersizedFlacIntervals() {
    return Stream.of(
        arguments("headers and footer alone", stereoRequest(), stereoFrames(1, 10)),
        arguments("one stereo frame one byte short", stereoRequest(), stereoFrames(1, 13)),
        arguments("twenty stereo frames one byte short", stereoRequest(), stereoFrames(20, 279)),
        arguments("twenty stereo frames in one byte", stereoRequest(), stereoFrames(20, 1)),
        arguments("one 7.1 frame one byte short", flacRequest().build(), surroundFrame(39)));
  }

  private static ProbeAttemptReport surroundFrame(int bytes) {
    return report(
        measured(oneFrame(0, 2_400).setMeasuredBytes(bytes)), List.of(intervals(AUDIO, bytes, 0)));
  }

  private static BitrateScanChunkRequest stereoRequest() {
    return stereoRequest(48_000);
  }

  private static BitrateScanChunkRequest stereoRequest(int rate) {
    return chunkRequest()
        .measurementVersion(3)
        .measuredStreamIndexes(List.of())
        .flacOutput(AUDIO, new FlacOutput(ChannelLayout.STEREO, new WrittenSamples(rate, 16)))
        .build();
  }

  private static ProbeAttemptReport stereoFrames(int frames, int bytes) {
    var stream = stereoStream(48_000).setEndTime(2_400L * frames);
    var counts =
        intervals(AUDIO, bytes, 0).toBuilder().setKeyframeIntervalPacketCounts(0, frames).build();
    return timedFrames(stream, counts);
  }

  private static BitrateScanChunkStream.Builder stereoStream(int rate) {
    return audio()
        .setTimeBaseDenominator(rate)
        .setFlacOutput(
            FlacEncodeOutput.newBuilder()
                .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO)
                .setBitDepth(16)
                .setSampleRateHz(rate));
  }

  @ParameterizedTest(name = "{0} Hz, {1} samples, {2} bytes")
  @CsvSource({
    "48000, 1, 15",
    "48000, 1, 29",
    "48000, 2, 33",
    "44100, 2205, 9120",
    "96000, 4800, 19824"
  })
  @DisplayName("Should accept a single FLAC frame when its payload fits its reported duration")
  void shouldAcceptASingleFlacFrameWhenItsPayloadFitsItsReportedDuration(
      int rate, int samples, int bytes) {
    var report = stereoFrameAtSample1000(rate, samples, bytes);

    assertThat(mapper.map(stereoRequest(rate), report))
        .isInstanceOf(BitrateScanChunkOutcome.Measured.class);
  }

  @ParameterizedTest(name = "{0} Hz, {1} samples, {2} bytes")
  @CsvSource({
    "48000, 0, 15",
    "48000, 1, 30",
    "48000, 2, 34",
    "44100, 2206, 16",
    "96000, 4800, 19825"
  })
  @DisplayName("Should reject a single FLAC frame when its duration or payload cannot fit")
  void shouldRejectASingleFlacFrameWhenItsDurationOrPayloadCannotFit(
      int rate, int samples, int bytes) {
    var request = stereoRequest(rate);
    var report = stereoFrameAtSample1000(rate, samples, bytes);

    assertThatThrownBy(() -> mapper.map(request, report))
        .isInstanceOf(ProbeContractViolationException.class);
  }

  private static ProbeAttemptReport stereoFrameAtSample1000(int rate, int samples, int bytes) {
    var first = 1_000L;
    var stream = stereoStream(rate).setFirstPresentationTime(first).setEndTime(first + samples);
    return timedFrames(stream, intervals(AUDIO, bytes, 0));
  }

  @Test
  @DisplayName("Should reject a FLAC payload when its interval contains no frames")
  void shouldRejectAFlacPayloadWhenItsIntervalContainsNoFrames() {
    var request = flacRequest().build();
    var counts =
        intervals(AUDIO, 4_000, 1).toBuilder().setKeyframeIntervalPacketCounts(1, 0).build();
    var report = timedFrames(oneFrame(0, 2_400), counts);

    assertThatThrownBy(() -> mapper.map(request, report))
        .isInstanceOf(ProbeContractViolationException.class);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("overlongFlacFrames")
  @DisplayName(
      "Should reject a single FLAC frame when its duration exceeds the output frame length")
  void shouldRejectASingleFlacFrameWhenItsDurationExceedsTheOutputFrameLength(
      String ignoredName, BitrateScanChunkStream.Builder stream) {
    var request = flacRequest().build();
    var report = timedFrames(stream, intervals(AUDIO, 4_000, 0));

    assertThatThrownBy(() -> mapper.map(request, report))
        .isInstanceOf(ProbeContractViolationException.class);
  }

  private static Stream<Arguments> overlongFlacFrames() {
    return Stream.of(
        arguments("one sample too long at 48 kHz", oneFrame(0, 2_401)),
        arguments("one second at 48 kHz", oneFrame(0, 48_000)),
        arguments("one sample too long after a late start", oneFrame(47_500, 49_901)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("impossibleFlacIntervals")
  @DisplayName(
      "Should reject FLAC frame counts when the reported times cannot cover their interval")
  void shouldRejectFlacFrameCountsWhenTheReportedTimesCannotCoverTheirInterval(
      String ignoredName,
      BitrateScanChunkStream.Builder stream,
      StreamMeasurementIntervals counts) {
    var request = flacRequest().build();
    var report = timedFrames(stream, counts);

    assertThatThrownBy(() -> mapper.map(request, report))
        .isInstanceOf(ProbeContractViolationException.class);
  }

  private static Stream<Arguments> impossibleFlacIntervals() {
    return Stream.of(
        arguments(
            "frame ends before the credited interval",
            oneFrame(0, 2_400),
            intervals(AUDIO, 0, 4_000)),
        arguments(
            "frame ends exactly at the interval start",
            oneFrame(45_600, 48_000),
            intervals(AUDIO, 0, 4_000)),
        arguments(
            "track starts exactly at the interval end",
            oneFrame(48_000, 50_400),
            intervals(AUDIO, 4_000, 0)),
        arguments(
            "crossing frame credited after its start",
            oneFrame(47_500, 49_900),
            intervals(AUDIO, 0, 4_000)),
        arguments(
            "the final frame could only start in the empty interval",
            flacStream().setEndTime(50_400),
            intervals(AUDIO, 4_000, 0).toBuilder().setKeyframeIntervalPacketCounts(0, 2).build()),
        arguments(
            "two starts in one sample",
            flacStream().setEndTime(1),
            intervals(AUDIO, 4_000, 0).toBuilder().setKeyframeIntervalPacketCounts(0, 2).build()),
        arguments(
            "21 starts in exactly one second",
            flacStream().setEndTime(48_000),
            intervals(AUDIO, 4_000, 0).toBuilder().setKeyframeIntervalPacketCounts(0, 21).build()),
        arguments(
            "21 frames in one sample",
            flacStream().setEndTime(1),
            intervals(AUDIO, 4_000, 0).toBuilder().setKeyframeIntervalPacketCounts(0, 21).build()),
        arguments(
            "22 frames in the first second of two",
            flacStream().setEndTime(96_000),
            intervals(AUDIO, 4_000, 70).toBuilder()
                .setKeyframeIntervalPacketCounts(0, 22)
                .build()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("possibleFlacIntervals")
  @DisplayName("Should accept FLAC frame counts when the frame starts fit the overlapping time")
  void shouldAcceptFlacFrameCountsWhenTheFrameStartsFitTheOverlappingTime(
      String ignoredName, BitrateScanChunkRequest request, ProbeAttemptReport report) {
    assertThat(mapper.map(request, report)).isInstanceOf(BitrateScanChunkOutcome.Measured.class);
  }

  private static Stream<Arguments> possibleFlacIntervals() {
    var request = flacRequest().build();
    var first = List.of(intervals(AUDIO, 4_000, 0));
    var second = List.of(intervals(AUDIO, 0, 4_000));
    return Stream.of(
        arguments(
            "frame crosses the next keyframe",
            request,
            report(measured(oneFrame(47_500, 49_900)), first)),
        arguments(
            "one-sample 7.1 tail",
            request,
            timedFrames(oneFrame(48_000, 48_001), intervals(AUDIO, 0, 41))),
        arguments(
            "last full frame crosses the keyframe by all but one sample",
            request,
            timedFrames(
                flacStream().setEndTime(50_399),
                intervals(AUDIO, 4_000, 0).toBuilder()
                    .setKeyframeIntervalPacketCounts(0, 2)
                    .build())),
        arguments("late start", request, report(measured(oneFrame(60_000, 62_400)), second)),
        arguments(
            "source gap",
            flacRequest()
                .keyframes(
                    List.of(
                        new KeyframePosition(0, 0),
                        new KeyframePosition(90_000, 90_000),
                        new KeyframePosition(180_000, 180_000)))
                .build(),
            report(
                measured(flacStream().setEndTime(98_400)), List.of(intervals(AUDIO, 42, 0, 58)))),
        arguments(
            "audio before the first video keyframe",
            flacRequest()
                .keyframes(
                    List.of(
                        new KeyframePosition(9_000, 9_000), new KeyframePosition(90_000, 90_000)))
                .build(),
            report(measured(oneFrame(0, 2_400)), first)),
        arguments(
            "fractional sample before a keyframe",
            flacRequest()
                .keyframes(
                    List.of(new KeyframePosition(0, 0), new KeyframePosition(90_001, 90_001)))
                .build(),
            report(measured(oneFrame(48_000, 50_400)), first)),
        arguments(
            "twenty starts in one second followed by a one-sample final frame",
            request,
            timedFrames(
                flacStream().setEndTime(48_001),
                intervals(AUDIO, 4_000, 70).toBuilder()
                    .setKeyframeIntervalPacketCounts(0, 20)
                    .build())));
  }

  private static ProbeAttemptReport timedFrames(
      BitrateScanChunkStream.Builder stream, StreamMeasurementIntervals counts) {
    var bytes =
        counts.getKeyframeIntervalBytesList().stream().mapToLong(Integer::toUnsignedLong).sum();
    var frames =
        counts.getKeyframeIntervalPacketCountsList().stream()
            .mapToLong(Integer::toUnsignedLong)
            .sum();
    return report(measured(stream.setMeasuredBytes(bytes).setPacketCount(frames)), List.of(counts));
  }

  private static BitrateScanChunkStream.Builder oneFrame(long first, long end) {
    return flacStream()
        .setPacketCount(1)
        .setMeasuredBytes(4_000)
        .setFirstPresentationTime(first)
        .setEndTime(end);
  }

  private static BitrateScanChunkRequest.BitrateScanChunkRequestBuilder flacRequest() {
    return chunkRequest()
        .measurementVersion(3)
        .measuredStreamIndexes(List.of())
        .flacOutput(AUDIO, SURROUND);
  }

  private static BitrateScanChunkStream.Builder flacStream() {
    return audio().setFlacOutput(SURROUND_OUTPUT).setEndTime(50_400);
  }

  @ParameterizedTest(name = "known source index zero = {0}")
  @ValueSource(booleans = {true, false})
  @DisplayName("Should report only FLAC unavailable when a requested track cannot be encoded")
  void shouldReportOnlyFlacUnavailableWhenARequestedTrackCannotBeEncoded(boolean known)
      throws IOException {
    var request = flacRequest().chosenVideoStreamIndex(2).flacOutput(0, SURROUND).build();
    var unavailable = BitrateScanFlacUnavailable.newBuilder();
    if (known) {
      unavailable.setStreamIndex(0);
    }

    var report =
        report(
            BitrateScanChunkResult.newBuilder().setFlacUnavailable(unavailable).build(), List.of());

    assertThat(mapper.map(request, ProbeAttemptReport.parseFrom(report.toByteArray())))
        .isEqualTo(
            new BitrateScanChunkOutcome.FlacUnavailable(
                known ? OptionalInt.of(0) : OptionalInt.empty()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidFlacRequests")
  @DisplayName("Should refuse a chunk when its measurement version and requested streams disagree")
  void shouldRefuseAChunkWhenItsMeasurementVersionAndRequestedStreamsDisagree(
      String ignoredName, BitrateScanChunkRequest.BitrateScanChunkRequestBuilder request) {
    assertThatThrownBy(request::build).isInstanceOf(IllegalArgumentException.class);
  }

  private static Stream<Arguments> invalidFlacRequests() {
    return Stream.of(
        arguments("packet version with FLAC outputs", flacRequest().measurementVersion(2)),
        arguments(
            "FLAC version without outputs",
            chunkRequest().measurementVersion(3).measuredStreamIndexes(List.of())),
        arguments(
            "FLAC version with packet streams",
            flacRequest().measuredStreamIndexes(List.of(VIDEO))),
        arguments("chosen video as audio", flacRequest().flacOutput(VIDEO, SURROUND)),
        arguments("negative audio index", flacRequest().flacOutput(-1, SURROUND)));
  }

  @Test
  @DisplayName("Should reject the output when FLAC cannot encode the named layout")
  void shouldRejectTheOutputWhenFlacCannotEncodeTheNamedLayout() {
    var samples = new WrittenSamples(48_000, 24);

    assertThatThrownBy(() -> new FlacOutput(ChannelLayout.TWO_POINT_ONE, samples))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidFlacReports")
  @DisplayName(
      "Should reject the report when its kind, streams, output or interval counts differ from the request")
  void shouldRejectTheReportWhenItsKindStreamsOutputOrIntervalCountsDifferFromTheRequest(
      String ignoredName, BitrateScanChunkRequest request, ProbeAttemptReport report) {
    assertThatThrownBy(() -> mapper.map(request, report))
        .isInstanceOf(ProbeContractViolationException.class);
  }

  private static Stream<Arguments> invalidFlacReports() {
    var flac = flacRequest().build();
    var parts = List.of(intervals(AUDIO, 42, 58));
    var unavailable =
        BitrateScanChunkResult.newBuilder()
            .setFlacUnavailable(BitrateScanFlacUnavailable.getDefaultInstance())
            .build();
    var copy =
        BitrateScanChunkResult.newBuilder()
            .setCopyChangesPackets(BitrateScanCopyChangesPackets.newBuilder().setStreamIndex(AUDIO))
            .build();
    return Stream.of(
        arguments(
            "packet chunk with FLAC output",
            chunk(),
            report(measured(video(), flacStream()), audioParts())),
        arguments("packet chunk with FLAC unavailable", chunk(), report(unavailable, List.of())),
        arguments("copy changes packets on a FLAC chunk", flac, report(copy, List.of())),
        arguments("unavailable with counts", flac, report(unavailable, parts)),
        arguments(
            "unavailable for unrequested stream",
            flac,
            report(
                unavailable.toBuilder()
                    .setFlacUnavailable(BitrateScanFlacUnavailable.newBuilder().setStreamIndex(2))
                    .build(),
                List.of())),
        arguments("missing output", flac, report(measured(audio()), parts)),
        arguments("missing stream", flac, report(measured(), List.of())),
        arguments("duplicate stream", flac, report(measured(flacStream(), flacStream()), parts)),
        arguments(
            "unrequested stream",
            flac,
            report(measured(flacStream().setStreamIndex(5)), List.of(intervals(5, 42, 58)))),
        arguments(
            "another layout",
            flac,
            report(
                measured(
                    flacStream()
                        .setFlacOutput(
                            SURROUND_OUTPUT.toBuilder()
                                .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO))),
                parts)),
        arguments(
            "unknown layout",
            flac,
            report(
                measured(
                    flacStream()
                        .setFlacOutput(SURROUND_OUTPUT.toBuilder().setChannelLayoutValue(999))),
                parts)),
        arguments(
            "another depth",
            flac,
            report(
                measured(flacStream().setFlacOutput(SURROUND_OUTPUT.toBuilder().setBitDepth(16))),
                parts)),
        arguments(
            "another rate",
            flac,
            report(
                measured(
                    flacStream()
                        .setFlacOutput(SURROUND_OUTPUT.toBuilder().setSampleRateHz(44_100))
                        .setTimeBaseDenominator(44_100)),
                parts)),
        arguments(
            "wrong sample time unit",
            flac,
            report(measured(flacStream().setTimeBaseNumerator(2)), parts)),
        arguments(
            "wrong sample time base",
            flac,
            report(measured(flacStream().setTimeBaseDenominator(44_100)), parts)),
        arguments(
            "final frame starts at the next chunk",
            flacRequest().end(Optional.of(new KeyframePosition(180_000, 180_000))).build(),
            report(measured(flacStream().setEndTime(98_400)), parts)),
        arguments(
            "negative start",
            flac,
            report(measured(flacStream().setFirstPresentationTime(-1)), parts)),
        arguments("no frame duration", flac, report(measured(flacStream().setEndTime(0)), parts)),
        arguments("no time for frames", flac, report(measured(flacStream().clearEndTime()), parts)),
        arguments("missing intervals", flac, report(measured(flacStream()), List.of())),
        arguments("extra stream intervals", flac, report(measured(flacStream()), audioParts())),
        arguments(
            "different totals", flac, report(measured(flacStream().setPacketCount(3)), parts)),
        arguments(
            "bytes without frames",
            flac,
            report(
                measured(flacStream().setPacketCount(1)),
                List.of(
                    parts.getFirst().toBuilder().setKeyframeIntervalPacketCounts(0, 0).build()))),
        arguments(
            "frames without bytes",
            flac,
            report(
                measured(flacStream().setMeasuredBytes(58)),
                List.of(parts.getFirst().toBuilder().setKeyframeIntervalBytes(0, 0).build()))));
  }

  private static BitrateScanChunkRequest chunk() {
    return chunkRequest().build();
  }

  private static BitrateScanChunkRequest.BitrateScanChunkRequestBuilder chunkRequest() {
    return BitrateScanChunkRequest.builder()
        .sourcePath(Path.of("/media/movie.mkv"))
        .attemptId(UUID.randomUUID())
        .measurementVersion(2)
        .chosenVideoStreamIndex(VIDEO)
        .measuredStreamIndexes(List.of(VIDEO, AUDIO))
        .timeBaseNumerator(1)
        .timeBaseDenominator(90_000)
        .keyframes(List.of(new KeyframePosition(0, 0), new KeyframePosition(90_000, 90_000)))
        .end(Optional.empty())
        .firstChunk(true);
  }

  private static BitrateScanChunkStream.Builder video() {
    return BitrateScanChunkStream.newBuilder()
        .setStreamIndex(VIDEO)
        .setMeasuredBytes(1_000)
        .setPacketCount(2)
        .setTimeBaseNumerator(1)
        .setTimeBaseDenominator(90_000)
        .setFirstPresentationTime(0)
        .setEndTime(180_000);
  }

  private static BitrateScanChunkStream.Builder audio() {
    return BitrateScanChunkStream.newBuilder()
        .setStreamIndex(AUDIO)
        .setMeasuredBytes(100)
        .setPacketCount(2)
        .setTimeBaseNumerator(1)
        .setTimeBaseDenominator(48_000)
        .setFirstPresentationTime(0)
        .setEndTime(96_000);
  }

  private static BitrateScanChunkResult measured(BitrateScanChunkStream.Builder... streams) {
    var measured = BitrateScanChunkStreams.newBuilder();
    Stream.of(streams).forEach(measured::addStreams);
    return BitrateScanChunkResult.newBuilder().setMeasured(measured).build();
  }

  /**
   * One stream with these bytes in consecutive intervals, and one packet in each interval that
   * holds bytes.
   */
  private static StreamMeasurementIntervals intervals(int streamIndex, int... bytes) {
    var intervals = StreamMeasurementIntervals.newBuilder().setStreamIndex(streamIndex);
    for (var intervalBytes : bytes) {
      intervals
          .addKeyframeIntervalBytes(intervalBytes)
          .addKeyframeIntervalPacketCounts(Math.min(intervalBytes, 1));
    }

    return intervals.build();
  }

  private static ProbeAttemptReport report(
      BitrateScanChunkResult result, List<StreamMeasurementIntervals> intervals) {
    return ProbeAttemptReport.newBuilder()
        .setResult(ProbeAttemptResult.newBuilder().setBitrateScanChunk(result))
        .addAllStreamMeasurementIntervals(intervals)
        .build();
  }

  private static ProbeAttemptReport report(ProbeAttemptResult.Builder result) {
    return ProbeAttemptReport.newBuilder().setResult(result).build();
  }
}
