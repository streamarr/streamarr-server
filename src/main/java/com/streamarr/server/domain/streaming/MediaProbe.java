package com.streamarr.server.domain.streaming;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.media.LearnedStreamEnd;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;

/**
 * The playback view of a probe outcome. {@code videoPlaybackFacts} is empty when the outcome's
 * probe version reports no playback facts, which every version before 4 does. {@code
 * streamMeasurements} is empty when the server holds no usable measurement of the file's streams.
 * {@code majorBrand} is empty unless the file is an MP4 or MOV file whose probe version 7 outcome
 * names one. {@code audioChannelLayout} is the first audio stream's channel layout as ffprobe names
 * it, and is empty when the probe stored none, which every version before 7 does. {@code
 * sourceSnapshot} names the source file that the stored outcome describes, and is empty for a probe
 * that playback did not read from a stored outcome. {@code scannedEndTimes} holds, by stream index,
 * each end time that a keyframe packet scan read from the stream's packets. {@code
 * streamsWithLearnedEnds} holds the index of each stream whose end time only a job attempt
 * reported.
 */
@Builder(toBuilder = true)
public record MediaProbe(
    Duration duration,
    @NonNull OptionalDouble framerate,
    int width,
    int height,
    String videoCodec,
    String audioCodec,
    long bitrate,
    OptionalInt audioChannels,
    @NonNull Optional<String> audioChannelLayout,
    OptionalLong audioBitrate,
    Optional<String> containerFormat,
    @NonNull Optional<String> majorBrand,
    List<StreamInfo> streams,
    @NonNull KeyframeKnowledge keyframes,
    @NonNull Optional<VideoPlaybackFacts> videoPlaybackFacts,
    @NonNull Optional<StreamMeasurements> streamMeasurements,
    @NonNull Optional<SourceFileSnapshot> sourceSnapshot,
    @NonNull Map<Integer, Duration> scannedEndTimes,
    @NonNull Set<Integer> streamsWithLearnedEnds) {

  /**
   * The least time by which a container's duration must run past the scanned media end before the
   * server reads the file as cut short. A healthy file's packets can end a little before its last
   * sample does: a Matroska file counts packet times in whole milliseconds, and a track's last
   * packet can state less time than its frame decodes to. The differences measured with the pinned
   * FFmpeg were 0.7 ms (FLAC) and 4.56 ms (AC-3), so 1 s is far more than any audio frame, and far
   * less than the error that a cut file's header makes.
   */
  static final Duration LEAST_HEADER_OVERSTATEMENT = Duration.ofSeconds(1);

  // ffprobe's names for PGS, VobSub and DVB subtitles.
  private static final Set<String> IMAGE_SUBTITLE_CODECS =
      Set.of("hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle");

  // The smallest high-definition picture is 1280 wide, and the largest standard-definition
  // picture is 576 high.
  private static final int HIGH_DEFINITION_WIDTH = 1280;
  private static final int STANDARD_DEFINITION_HEIGHT = 576;

  public MediaProbe {
    streamsWithLearnedEnds = Set.copyOf(streamsWithLearnedEnds);
    if (audioChannels == null) {
      audioChannels = OptionalInt.empty();
    }
    if (audioBitrate == null) {
      audioBitrate = OptionalLong.empty();
    }
    if (streams == null) {
      streams = List.of();
    }

    scannedEndTimes = Map.copyOf(scannedEndTimes);
  }

  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class MediaProbeBuilder {
    private Optional<String> containerFormat = Optional.empty();
    private Optional<String> majorBrand = Optional.empty();
    private Optional<String> audioChannelLayout = Optional.empty();
    private OptionalDouble framerate = OptionalDouble.empty();
    private Optional<VideoPlaybackFacts> videoPlaybackFacts = Optional.empty();
    private Optional<StreamMeasurements> streamMeasurements = Optional.empty();
    private Optional<SourceFileSnapshot> sourceSnapshot = Optional.empty();
    private Map<Integer, Duration> scannedEndTimes = Map.of();
    private Set<Integer> streamsWithLearnedEnds = Set.of();
  }

  /**
   * The size that a player shows and that an encode scales from, after the container's cropping and
   * the stream's rotation. Without playback facts, the probed width and height.
   */
  public PictureSize displayedSize() {
    var coded = new PictureSize(width, height);
    return videoPlaybackFacts.map(facts -> facts.displayedSize(coded)).orElse(coded);
  }

  /**
   * The assumed source matrix of the chosen video stream (ADR 0013): BT.709 when the probed picture
   * is at least 1280 wide or more than 576 high, else BT.601. Empty when the stream names a matrix,
   * when the probe stored no color facts, and when the stream's compatible base is PQ, HLG or none.
   */
  public Optional<AssumedSourceMatrix> assumedSourceMatrix() {
    return videoPlaybackFacts
        .filter(facts -> hasSdrOrUnspecifiedBase(facts.dynamicRange()))
        .flatMap(VideoPlaybackFacts::videoProperties)
        .filter(properties -> properties.matrixCoefficients().isEmpty())
        .map(_ -> matrixOfThePictureSize());
  }

  // An encode converts only such a source without tone mapping (ADR 0013).
  private static boolean hasSdrOrUnspecifiedBase(VideoDynamicRange range) {
    return switch (range.compatibleBase()) {
      case SDR, UNSPECIFIED -> true;
      case PQ, HLG, NONE -> false;
    };
  }

  private AssumedSourceMatrix matrixOfThePictureSize() {
    if (width >= HIGH_DEFINITION_WIDTH || height > STANDARD_DEFINITION_HEIGHT) {
      return AssumedSourceMatrix.BT709;
    }

    return AssumedSourceMatrix.BT601;
  }

  /**
   * Whether the chosen video stream is interlaced: its stored field order is TT, BB, TB or BT. A
   * progressive or unspecified order counts as progressive (streamarr/streamarr-server#653).
   */
  public boolean isInterlaced() {
    return videoPlaybackFacts.flatMap(VideoPlaybackFacts::interlacedFieldOrder).isPresent();
  }

  /** The file's source container, or empty when the probe's facts name no single one. */
  public Optional<SourceContainer> sourceContainer() {
    return containerFormat.flatMap(format -> SourceContainer.ofProbedFormat(format, majorBrand));
  }

  public List<StreamInfo> audioStreams() {
    return streams.stream().filter(s -> "audio".equals(s.codecType())).toList();
  }

  /**
   * The file's audio streams in stream order. {@link #audioStreams} lists the session's audio track
   * first instead, once {@link #withSessionAudioTrackAt} has chosen one.
   */
  public List<StreamInfo> audioStreamsInStreamOrder() {
    return audioStreams().stream().sorted(Comparator.comparingInt(StreamInfo::index)).toList();
  }

  /**
   * The position, counting from 0, of the stream session's audio track among the file's audio
   * tracks in stream order, or empty when the file has no audio track. The stream session plays the
   * first audio stream that the probe lists.
   */
  public OptionalInt sessionAudioTrackPosition() {
    var tracks = audioStreams();
    if (tracks.isEmpty()) {
      return OptionalInt.empty();
    }

    var sessionTrack = tracks.getFirst().index();
    return OptionalInt.of(
        (int) tracks.stream().filter(track -> track.index() < sessionTrack).count());
  }

  /**
   * Whether every player that cannot select an audio track starts on the file's first audio track
   * in stream order (ADR 0045). Chromium and Firefox start on the first audio track, whatever a
   * Matroska track's default flag says. In an MP4 or MOV file, Chromium skips every audio track
   * whose enabled flag, which the probe reports as the default flag, is clear, unless no audio or
   * video track has the flag set; it plays no audio when only a video track has it. True when the
   * file has no audio track.
   */
  public boolean startsOnTheFirstAudioTrack() {
    var inStreamOrder = audioStreamsInStreamOrder();
    if (inStreamOrder.isEmpty() || !marksEnabledTracks()) {
      return true;
    }

    return inStreamOrder.getFirst().isDefault() || noAudioOrVideoTrackIsEnabled();
  }

  private boolean noAudioOrVideoTrackIsEnabled() {
    return streams.stream()
        .filter(stream -> "audio".equals(stream.codecType()) || "video".equals(stream.codecType()))
        .noneMatch(StreamInfo::isDefault);
  }

  // Chromium reads the enabled flag only in the files that FFmpeg's MP4 and MOV demuxer reads.
  private boolean marksEnabledTracks() {
    return sourceContainer()
        .filter(container -> container == SourceContainer.MP4 || container == SourceContainer.MOV)
        .isPresent();
  }

  /**
   * This probe with the audio track at {@code position}, counting from 0 among the file's audio
   * tracks in stream order, as the session's audio track: it takes the first audio stream's place,
   * and the probe's audio facts come from it. {@code position} must name one of the file's audio
   * tracks.
   */
  public MediaProbe withSessionAudioTrackAt(int position) {
    var inStreamOrder = audioStreamsInStreamOrder();
    return withSessionAudioStream(inStreamOrder.get(position));
  }

  /**
   * This probe with {@code stream} as the session's audio track: it takes the first audio stream's
   * place, and the probe's audio facts come from it. {@code stream} must be one of the probe's
   * audio streams.
   */
  public MediaProbe withSessionAudioStream(@NonNull StreamInfo stream) {
    var firstAudio = audioStreams().getFirst();
    if (stream == firstAudio) {
      return this;
    }

    // The chosen stream takes the first audio stream's place, so every other stream keeps its
    // order.
    var reordered = new ArrayList<StreamInfo>(streams.size());
    for (var current : streams) {
      if (current == firstAudio) {
        reordered.add(stream);
      }

      if (current != stream) {
        reordered.add(current);
      }
    }

    return toBuilder()
        .streams(List.copyOf(reordered))
        .audioCodec(stream.codec().orElse(null))
        .audioChannels(stream.channels())
        .audioChannelLayout(stream.audioProperties().flatMap(AudioStreamProperties::channelLayout))
        .audioBitrate(stream.bitrate())
        .build();
  }

  /**
   * Whether a forced PGS, VobSub or DVB subtitle track is in the language of any audio track. The
   * player shows such a track while subtitles are off (streamarr/streamarr-server#506), whichever
   * audio track plays.
   */
  public boolean hasForcedImageSubtitleInAnAudioLanguage() {
    var languages =
        audioStreams().stream()
            .flatMap(stream -> stream.language().stream())
            .map(LanguageCodes::canonical)
            .collect(Collectors.toSet());
    return subtitleStreams().stream()
        .filter(StreamInfo::isForced)
        .filter(stream -> stream.codec().filter(IMAGE_SUBTITLE_CODECS::contains).isPresent())
        .flatMap(stream -> stream.language().stream())
        .anyMatch(language -> languages.contains(LanguageCodes.canonical(language)));
  }

  /**
   * This probe with the audio stream that the session plays first among the streams, and the audio
   * facts taken from it, so every decision about the session's audio reads that stream (ADR 0043).
   * The stream is the first eligible stream in the first of {@code languages}, in order, that the
   * file holds: one in exactly that language before one that shares its base language. A
   * commentary, an audio description, a clean-effects stream and a dependent stream are never
   * eligible, whether a disposition or the stream's name marks them. When no language matches, the
   * file's own default plays: the first eligible stream whose default flag is set, else the first
   * eligible stream. When no stream is eligible, the same rule picks among the streams that are not
   * dependent, and a file of dependent streams alone keeps its first audio stream.
   */
  public MediaProbe withSessionAudio(@NonNull List<Language> languages) {
    var eligible = audioStreams().stream().filter(MediaProbe::isEligibleSessionAudio).toList();
    var complete = audioStreams().stream().filter(stream -> !isDependent(stream)).toList();
    return languages.stream()
        .flatMap(language -> matchingAudio(eligible, language).stream())
        .findFirst()
        .or(() -> fileDefault(eligible))
        .or(() -> fileDefault(complete))
        .map(this::withSessionAudioStream)
        .orElse(this);
  }

  /**
   * The stream session's default track candidates (ADR 0043): the session's audio track, then every
   * other eligible audio stream of the file in the session track's language, in stream order. The
   * session's track is a candidate even when it is not eligible itself, and two untagged tracks
   * share a language. Empty when the file has no audio.
   */
  public List<StreamInfo> defaultTrackCandidates() {
    var tracks = audioStreams();
    if (tracks.isEmpty()) {
      return List.of();
    }

    var sessionTrack = tracks.getFirst();
    var sessionLanguage = languageOf(sessionTrack);
    var others =
        tracks.stream()
            .skip(1)
            .filter(MediaProbe::isEligibleSessionAudio)
            .filter(stream -> languageOf(stream).equals(sessionLanguage))
            .sorted(Comparator.comparingInt(StreamInfo::index))
            .toList();
    return Stream.concat(Stream.of(sessionTrack), others.stream()).toList();
  }

  private static Optional<StreamInfo> fileDefault(List<StreamInfo> candidates) {
    return candidates.stream()
        .filter(StreamInfo::isDefault)
        .findFirst()
        .or(() -> candidates.stream().findFirst());
  }

  private static boolean isDependent(StreamInfo stream) {
    return stream.audioProperties().filter(AudioStreamProperties::dependent).isPresent();
  }

  private static Optional<StreamInfo> matchingAudio(List<StreamInfo> eligible, Language language) {
    return eligible.stream()
        .filter(stream -> languageOf(stream).filter(language::equals).isPresent())
        .findFirst()
        .or(
            () ->
                eligible.stream()
                    .filter(
                        stream ->
                            languageOf(stream)
                                .filter(tagged -> tagged.base() == language.base())
                                .isPresent())
                    .findFirst());
  }

  private static Optional<Language> languageOf(StreamInfo stream) {
    return stream.language().flatMap(Language::ofFileCode);
  }

  private static boolean isEligibleSessionAudio(StreamInfo stream) {
    if (stream.comment().orElse(false)
        || AudioTrackMarks.isNamedCommentaryOrAudioDescription(stream)) {
      return false;
    }

    return stream
        .audioProperties()
        .filter(
            properties ->
                properties.visualImpaired()
                    || properties.descriptions()
                    || properties.cleanEffects()
                    || properties.dependent())
        .isEmpty();
  }

  public List<StreamInfo> subtitleStreams() {
    return streams.stream().filter(s -> "subtitle".equals(s.codecType())).toList();
  }

  /** The chosen video stream's probed end time, or empty when the probe states none. */
  public Optional<Duration> videoEndTime() {
    return chosenVideoStream().flatMap(StreamInfo::endTime);
  }

  /** The chosen video's packet-scan end, excluding header and job-attempt end times. */
  public Optional<Duration> scannedVideoEnd() {
    return chosenVideoStream().flatMap(this::scannedEndTimeOf);
  }

  /**
   * Where the media that a stream session delivers ends: the later of the end times that a keyframe
   * packet scan read from the packets of the chosen video stream and of the session's audio stream,
   * or the video's alone in a file without audio (ADR 0037, early ends). Every variant's media
   * playlist and every job attempt end there, so a stream that ends first is held or padded up to
   * it, and no copy is advertised past it. While no scan has read the end time of one of those
   * streams, the media ends at the container's duration. An end time that only the container header
   * states for a stream never moves the media's end, and neither does one that a job attempt
   * reported: an attempt's FFmpeg can stop at a read error and still complete, where a scan fails.
   * The container's duration also stands while it runs less than {@link
   * #LEAST_HEADER_OVERSTATEMENT} past the scanned end, so a healthy file is never advertised
   * shorter than its header states. The end counts up to the next whole millisecond, the unit of
   * the segment list, so the list never ends before the last sample does. A direct-play stream
   * session reads {@link #directPlayMediaEnd} instead.
   */
  public Duration mediaEnd() {
    var sessionAudio = sessionAudioStream().stream().toList();
    return mediaEndWith(sessionAudio);
  }

  /**
   * Where the media that a direct-play stream session delivers ends: the media end, read from the
   * chosen video stream and every audio stream of the file instead of the session's audio stream
   * alone. Direct play sends the whole file, and a player that can select an audio track inside it
   * switches tracks without telling the server (ADR 0045). While no scan has read the end time of
   * one of those streams, the media ends at the container's duration.
   */
  public Duration directPlayMediaEnd() {
    return mediaEndWith(audioStreams());
  }

  private Duration mediaEndWith(List<StreamInfo> deliveredAudio) {
    var end =
        scannedEndOf(deliveredAudio)
            .filter(scannedEnd -> !headerAgreesWith(scannedEnd))
            .orElse(duration);
    return countedUpToAWholeMillisecond(end);
  }

  private static Duration countedUpToAWholeMillisecond(Duration time) {
    var countedDown = Duration.ofMillis(time.toMillis());
    if (countedDown.equals(time)) {
      return time;
    }

    return countedDown.plusMillis(1);
  }

  // A scanned end past the container's duration replaces it: that header understates the file.
  private boolean headerAgreesWith(Duration scannedEnd) {
    var overstatement = duration.minus(scannedEnd);
    return !overstatement.isNegative() && overstatement.compareTo(LEAST_HEADER_OVERSTATEMENT) < 0;
  }

  // The latest scanned end of the chosen video stream and of each delivered audio stream, or empty
  // while no scan has read one of them.
  private Optional<Duration> scannedEndOf(List<StreamInfo> deliveredAudio) {
    var latest = chosenVideoStream().flatMap(this::scannedEndTimeOf);
    for (var audio : deliveredAudio) {
      latest =
          latest.flatMap(end -> scannedEndTimeOf(audio).map(audioEnd -> laterOf(audioEnd, end)));
    }

    return latest;
  }

  private static Duration laterOf(Duration first, Duration second) {
    if (first.compareTo(second) > 0) {
      return first;
    }

    return second;
  }

  private Optional<Duration> scannedEndTimeOf(StreamInfo stream) {
    return Optional.ofNullable(scannedEndTimes.get(stream.index()));
  }

  /**
   * Whether the chosen video stream's probed end time lies at least {@code margin} before both the
   * {@link #mediaEnd}, to which every media playlist of the session runs, and the latest end time
   * that the rule counts (ADR 0037, early ends). Where a keyframe packet scan read the ends of the
   * two streams that the session delivers, the rule counts only those two ends, so no other stream
   * of the file, such as an audio track that the session does not play, makes the video end early.
   * That holds also while the container's duration stands as the media end, because it runs less
   * than {@link #LEAST_HEADER_OVERSTATEMENT} past the later scanned end. Where no scan read them,
   * the media end is the container's duration, and the rule counts the end that the probe states
   * for every stream of the file, so the video ends early only when another stream's stated end
   * also lies that far past it. A container's duration that runs past every stream's end therefore
   * never makes a stream end early by itself. A stream whose end time the probe does not state
   * never ends early.
   */
  public boolean videoEndsEarly(@NonNull Duration margin) {
    return endsEarly(chosenVideoStream(), margin);
  }

  /**
   * Whether the session's audio stream ends at least {@code margin} before both the media end and
   * the latest end time that the rule counts, by the rule of {@link #videoEndsEarly}.
   */
  public boolean sessionAudioEndsEarly(@NonNull Duration margin) {
    return endsEarly(sessionAudioStream(), margin);
  }

  // The session plays the first audio stream that the probe lists.
  private Optional<StreamInfo> sessionAudioStream() {
    return audioStreams().stream().findFirst();
  }

  /** The selected audio's header or scanned end, excluding an end learned by a job attempt. */
  public Optional<Duration> probedSessionAudioEnd() {
    return sessionAudioStream()
        .filter(stream -> !streamsWithLearnedEnds.contains(stream.index()))
        .flatMap(StreamInfo::endTime);
  }

  private Optional<StreamInfo> chosenVideoStream() {
    return videoPlaybackFacts.flatMap(
        facts -> streams.stream().filter(s -> s.index() == facts.streamIndex()).findFirst());
  }

  private boolean endsEarly(Optional<StreamInfo> stream, Duration margin) {
    var sourceEnd = advertisedSourceEnd();
    return stream
        .flatMap(StreamInfo::endTime)
        .filter(end -> sourceEnd.compareTo(end.plus(margin)) >= 0)
        .isPresent();
  }

  // The earlier of the media end and the latest end time that the rule counts: the later scanned
  // end of the two delivered streams, or, until a scan has read both, the latest end time that the
  // probe states for a stream of the file.
  private Duration advertisedSourceEnd() {
    var mediaEnd = mediaEnd();
    return scannedEndOf(sessionAudioStream().stream().toList())
        .or(this::latestStatedEnd)
        .filter(latestEnd -> latestEnd.compareTo(mediaEnd) < 0)
        .orElse(mediaEnd);
  }

  private Optional<Duration> latestStatedEnd() {
    return streams.stream()
        .flatMap(stream -> stream.endTime().stream())
        .max(Comparator.naturalOrder());
  }

  /**
   * This probe with each learned end time as its stream's end time (ADR 0037, early ends). An end
   * time that a keyframe packet scan read replaces the end time that the container header states,
   * because the header of a truncated file states the length of the whole file. An end time that a
   * job attempt learned only fills an end time that the header does not state, because the
   * attempt's FFmpeg can stop at a read error and still complete. Only the end times that a
   * keyframe packet scan read count toward {@link #mediaEnd}.
   */
  public MediaProbe withLearnedEndTimes(@NonNull List<LearnedStreamEnd> learned) {
    var learnedByIndex =
        learned.stream()
            .collect(Collectors.toMap(LearnedStreamEnd::streamIndex, Function.identity()));
    var scannedByIndex =
        learned.stream()
            .filter(LearnedStreamEnd::fromPacketScan)
            .collect(Collectors.toMap(LearnedStreamEnd::streamIndex, LearnedStreamEnd::endTime));
    var withLearned =
        streams.stream().map(stream -> withLearnedEndTime(stream, learnedByIndex)).toList();
    var learnedIndices = new HashSet<>(streamsWithLearnedEnds);
    streams.stream()
        .filter(stream -> stream.endTime().isEmpty())
        .map(StreamInfo::index)
        .filter(learnedByIndex::containsKey)
        .filter(index -> !learnedByIndex.get(index).fromPacketScan())
        .forEach(learnedIndices::add);
    learnedIndices.removeAll(scannedByIndex.keySet());
    return toBuilder()
        .streams(withLearned)
        .scannedEndTimes(scannedByIndex)
        .streamsWithLearnedEnds(learnedIndices)
        .build();
  }

  private static StreamInfo withLearnedEndTime(
      StreamInfo stream, Map<Integer, LearnedStreamEnd> learnedByIndex) {
    var learned = learnedByIndex.get(stream.index());
    if (learned == null) {
      return stream;
    }

    if (stream.endTime().isPresent() && !learned.fromPacketScan()) {
      return stream;
    }

    return stream.toBuilder().endTime(Optional.of(learned.endTime())).build();
  }

  /** Whether the probe lists the stream and its container header states no end time for it. */
  public boolean statesNoEndTimeFor(int streamIndex) {
    return streams.stream()
        .anyMatch(stream -> stream.index() == streamIndex && stream.endTime().isEmpty());
  }
}
