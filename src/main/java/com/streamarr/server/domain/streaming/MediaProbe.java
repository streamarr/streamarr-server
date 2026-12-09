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
 * The playback view of a probe outcome; facts its probe version did not report are empty. {@code
 * scannedEndTimes} holds the end times a keyframe packet scan read, by stream index, and {@code
 * streamsWithLearnedEnds} the streams whose end time only a job attempt reported.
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
   * How far a container's duration must run past the scanned media end to mark the file cut short.
   * Healthy packets end a little early (0.7 ms FLAC, 4.56 ms AC-3 with the pinned FFmpeg), so 1 s
   * is far above any audio frame and far below a cut file's header error (ADR 0094).
   */
  static final Duration LEAST_HEADER_OVERSTATEMENT = Duration.ofSeconds(1);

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
   * Whether players that cannot select an audio track start on the first (ADR 0045). Chromium skips
   * each MP4 or MOV audio track whose enabled flag (the probe's default flag) is clear unless no
   * track sets it, and plays no audio when only video sets it. True without audio.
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
   * tracks in stream order, as the session's audio track and the source of its audio facts.
   */
  public MediaProbe withSessionAudioTrackAt(int position) {
    var inStreamOrder = audioStreamsInStreamOrder();
    return withSessionAudioStream(inStreamOrder.get(position));
  }

  /**
   * This probe with {@code stream} as the session's audio track: it takes the first audio stream's
   * place, every other stream keeps its order, and the probe's audio facts come from it. The stream
   * must be one of the probe's audio streams.
   */
  public MediaProbe withSessionAudioStream(@NonNull StreamInfo stream) {
    var firstAudio = audioStreams().getFirst();
    if (stream == firstAudio) {
      return this;
    }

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
   * The first forced PGS, VobSub or DVB subtitle track in the language of each audio track, which
   * the player shows while subtitles are off (ADR 0097), whichever audio track plays.
   */
  public List<StreamInfo> forcedImageSubtitlesInAnAudioLanguage() {
    return audioStreams().stream()
        .map(audio -> forcedImageTrack(forcedSubtitlesInTheLanguageOf(audio)))
        .flatMap(Optional::stream)
        .distinct()
        .toList();
  }

  /**
   * The first forced PGS, VobSub or DVB subtitle track in stream order in the language of the
   * session's audio track (ADR 0097); empty when that track's tag names no known language.
   */
  public Optional<StreamInfo> forcedImageSubtitleInTheSessionAudioLanguage() {
    return forcedImageTrack(forcedSubtitlesInTheSessionAudioLanguage());
  }

  /** Whether a forced text subtitle track is in the language of the session's audio track. */
  public boolean hasForcedTextSubtitleInTheSessionAudioLanguage() {
    return forcedSubtitlesInTheSessionAudioLanguage().stream().anyMatch(StreamInfo::isTextSubtitle);
  }

  private List<StreamInfo> forcedSubtitlesInTheSessionAudioLanguage() {
    return audioStreams().stream()
        .findFirst()
        .map(this::forcedSubtitlesInTheLanguageOf)
        .orElse(List.of());
  }

  private List<StreamInfo> forcedSubtitlesInTheLanguageOf(StreamInfo audio) {
    var language = languageOf(audio);
    if (language.isEmpty()) {
      return List.of();
    }

    return subtitleTracksInStreamOrder().stream()
        .filter(StreamInfo::isForced)
        .filter(stream -> languageOf(stream).equals(language))
        .toList();
  }

  private static Optional<StreamInfo> forcedImageTrack(List<StreamInfo> forcedTracks) {
    return forcedTracks.stream()
        .filter(stream -> stream.codec().flatMap(ImageSubtitleFormat::ofProbedCodec).isPresent())
        .findFirst();
  }

  /**
   * This probe with the session's audio stream first and its audio facts taken from it: the first
   * eligible stream in the first of {@code languages} the file holds, an exact language before a
   * shared base language, else the file's default track (ADR 0043).
   */
  public MediaProbe withSessionAudio(@NonNull List<Language> languages) {
    var eligible = audioStreams().stream().filter(MediaProbe::isEligibleSessionAudio).toList();
    return languages.stream()
        .flatMap(language -> matchingAudio(eligible, language).stream())
        .findFirst()
        .or(this::defaultAudioTrack)
        .map(this::withSessionAudioStream)
        .orElse(this);
  }

  /**
   * The file's default track (ADR 0043): the first eligible stream in stream order whose default
   * flag is set, else the first eligible stream. When no stream is eligible, the same rule picks
   * among the streams that are not dependent. Empty when the file has no audio.
   */
  public Optional<StreamInfo> defaultAudioTrack() {
    var inStreamOrder = audioStreamsInStreamOrder();
    var eligible = inStreamOrder.stream().filter(MediaProbe::isEligibleSessionAudio).toList();
    var complete = inStreamOrder.stream().filter(stream -> !isDependent(stream)).toList();
    return fileDefault(eligible).or(() -> fileDefault(complete));
  }

  /**
   * The session's audio track, then each other eligible stream in its language, in stream order
   * (ADR 0043). Two tracks share a language only when their tags name the same one, or none names
   * one. The session's track counts even when it is not eligible.
   */
  public List<StreamInfo> defaultTrackCandidates() {
    var tracks = audioStreams();
    if (tracks.isEmpty()) {
      return List.of();
    }

    var sessionTrack = tracks.getFirst();
    var sessionLanguage = canonicalLanguageOf(sessionTrack);
    var others =
        tracks.stream()
            .skip(1)
            .filter(MediaProbe::isEligibleSessionAudio)
            .filter(stream -> canonicalLanguageOf(stream).equals(sessionLanguage))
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

  // An absent tag, a blank tag and "und" name one unspecified language, which matches only another
  // unspecified track.
  private static Optional<String> canonicalLanguageOf(StreamInfo stream) {
    return stream
        .language()
        .map(LanguageCodes::canonical)
        .filter(tag -> !tag.isEmpty() && !tag.equals("und"));
  }

  private static boolean isEligibleSessionAudio(StreamInfo stream) {
    if (stream.comment().orElse(false)
        || AudioTrackMarks.isNamedCommentaryOrAudioDescription(stream)
        || AudioTrackMarks.isNamedMusicAndEffects(stream)) {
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

  /**
   * The file's subtitle tracks of every format in stream order, in which a track's position counts
   * from 0. Subtitle files beside the media file follow every track inside it (ADR 0097).
   */
  public List<StreamInfo> subtitleTracksInStreamOrder() {
    return subtitleStreams().stream().sorted(Comparator.comparingInt(StreamInfo::index)).toList();
  }

  /**
   * The subtitle track at {@code position}, counting from 0 among the file's subtitle tracks of
   * every format in stream order, or empty when the file holds no track there.
   */
  public Optional<StreamInfo> subtitleTrackAt(int position) {
    var tracks = subtitleTracksInStreamOrder();
    if (position < 0 || position >= tracks.size()) {
      return Optional.empty();
    }

    return Optional.of(tracks.get(position));
  }

  /**
   * The image subtitle track at {@code position} as an encode burns it in; empty for a text track.
   */
  public Optional<BurnedInSubtitle> burnedInSubtitleAt(int position) {
    return subtitleTrackAt(position).flatMap(BurnedInSubtitle::of);
  }

  /** The language of the first subtitle stream that the file flags default, in stream order. */
  public Optional<Language> defaultSubtitleLanguage() {
    return subtitleStreams().stream()
        .filter(StreamInfo::isDefault)
        .min(Comparator.comparingInt(StreamInfo::index))
        .flatMap(MediaProbe::languageOf);
  }

  /** The chosen video stream's probed end time, or empty when the probe states none. */
  public Optional<Duration> videoEndTime() {
    return chosenVideoStream().flatMap(StreamInfo::endTime);
  }

  /** The chosen video's packet-scan end, excluding header and job-attempt end times. */
  public Optional<Duration> scannedVideoEnd() {
    return chosenVideoStream().flatMap(this::scannedEndTimeOf);
  }

  /** The stream's packet-scan end, excluding header and job-attempt end times. */
  public Optional<SourceStreamEnd> scannedStreamEnd(int streamIndex) {
    return Optional.ofNullable(scannedEndTimes.get(streamIndex))
        .map(end -> new SourceStreamEnd(streamIndex, end));
  }

  /**
   * Where the session's media ends, from the chosen video and session audio streams (ADR 0094),
   * rounded up to the whole millisecond of the segment list so it never ends before the last
   * sample. A direct-play session reads {@link #directPlayMediaEnd} instead.
   */
  public Duration mediaEnd() {
    var sessionAudio = sessionAudioStream().stream().toList();
    return mediaEndWith(sessionAudio);
  }

  /**
   * The {@link #mediaEnd} of a direct-play session, from every audio stream of the file: direct
   * play sends the whole file, and a player may switch tracks without telling the server (ADR
   * 0045).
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
   * Whether the chosen video stream ends at least {@code margin} before both the {@link #mediaEnd}
   * and the latest end the rule counts (ADR 0094): the two delivered streams once scans read them,
   * else every stream's stated end. A stream whose end the probe does not state never ends early.
   */
  public boolean videoEndsEarly(@NonNull Duration margin) {
    return endsEarly(chosenVideoStream(), margin);
  }

  /**
   * Whether {@code track} ends at least {@code margin} before both the media end and the latest end
   * time that the rule counts, by the rule of {@link #videoEndsEarly} (ADR 0037, early ends).
   */
  public boolean audioTrackEndsEarly(@NonNull StreamInfo track, @NonNull Duration margin) {
    return endsEarly(Optional.of(track), margin);
  }

  /**
   * Whether the session's audio stream ends at least {@code margin} before both the media end and
   * the latest end time that the rule counts, by the rule of {@link #videoEndsEarly}.
   */
  public boolean sessionAudioEndsEarly(@NonNull Duration margin) {
    return sessionAudioStream().map(track -> audioTrackEndsEarly(track, margin)).orElse(false);
  }

  /**
   * Whether the session's audio stream is one that a copied-streams-without-samples failure named,
   * which ends the audio early whatever end the probe stored for it (ADR 0094).
   */
  public boolean sessionAudioStreamEndsEarly(@NonNull Set<Integer> streamsEndingEarly) {
    return sessionAudioStream()
        .filter(stream -> streamsEndingEarly.contains(stream.index()))
        .isPresent();
  }

  /** The audio track the stream session plays: the first audio stream that the probe lists. */
  public Optional<StreamInfo> sessionAudioStream() {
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
   * This probe with each learned end time as its stream's end (ADR 0094). A scanned end replaces
   * the header's, which a truncated file overstates; an attempt's end only fills a missing one,
   * since its FFmpeg can stop at a read error and still complete. Only scanned ends move the end.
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
