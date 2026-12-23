package com.streamarr.server.domain.streaming;

import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import lombok.Builder;
import lombok.Getter;
import lombok.NonNull;

@Getter
@Builder
public class StreamSession {

  private static final String DEFAULT_VARIANT = "default";

  /** This start of the stream session, which a later start with the same identifier replaces. */
  @NonNull private final StreamSessionRegistration registration;

  @NonNull private final UUID playbackSessionId;
  @NonNull private final UUID mediaFileId;
  @NonNull private final PlaybackAuthority authority;
  @NonNull private final Path sourcePath;
  private final MediaProbe mediaProbe;
  @NonNull @Builder.Default private final Optional<Duration> fixedMediaEnd = Optional.empty();
  // Null for a direct-play stream session, which starts no job attempt.
  private final TranscodeDecision transcodeDecision;
  private final StreamingOptions options;
  private final Instant createdAt;
  @Builder.Default private final StreamDelivery delivery = StreamDelivery.HLS;

  /** Where playback of the stream session starts on the media timeline. */
  @Getter(lombok.AccessLevel.NONE)
  private final Duration startPosition;

  /** The source container that a direct-play stream session serves. */
  @Getter(lombok.AccessLevel.NONE)
  private final SourceContainer sourceContainer;

  /**
   * The position, among the file's audio tracks in stream order, of the audio track that a
   * direct-play stream session's player selects. Empty for an HLS stream session and for a file
   * without audio.
   */
  @NonNull @Builder.Default
  private final OptionalInt directPlayAudioTrackPosition = OptionalInt.empty();

  @Getter(lombok.AccessLevel.NONE)
  @Builder.Default
  private final Map<String, TranscodeHandle> variantHandles = new ConcurrentHashMap<>();

  /**
   * The encoder of each encoded variant, by label, which the server chooses when the stream session
   * starts (ADR 0098). A copy has none.
   */
  @NonNull @Builder.Default private final Map<String, VariantEncoder> variantEncoders = Map.of();

  @Builder.Default private final List<QualityVariant> variants = Collections.emptyList();

  /** The subtitle extraction attempt that an HLS stream session reads, and its renditions. */
  @NonNull @Builder.Default
  private final StreamSessionSubtitles subtitles = StreamSessionSubtitles.none();

  /**
   * The subtitle rendition that playback starts on (ADR 0096); empty when no full subtitle does.
   */
  @NonNull @Builder.Default
  private final Optional<SubtitleRendition> startingSubtitleRendition = Optional.empty();

  /** The subtitle mode that applied when the stream session started (ADR 0096). */
  @NonNull @Builder.Default
  private final SubtitlePreferenceMode subtitleMode = SubtitlePreferenceMode.FORCED;

  /** The subtitle mode that applies once the viewer turns subtitles off (ADR 0096). */
  @NonNull @Builder.Default
  private final SubtitlePreferenceMode subtitleModeAfterOff = SubtitlePreferenceMode.FORCED;

  @Getter(lombok.AccessLevel.NONE)
  @Builder.Default
  private final AtomicInteger currentSegment = new AtomicInteger();

  @Getter(lombok.AccessLevel.NONE)
  @Builder.Default
  private final AtomicReference<PlaybackSnapshot> playbackSnapshot =
      new AtomicReference<>(new PlaybackSnapshot(0, PlaybackState.STOPPED, Instant.now()));

  // Unlike the playback snapshot, which every request touches, it changes only with a report.
  @Getter(lombok.AccessLevel.NONE)
  @Builder.Default
  private final AtomicReference<TimelineReport> latestTimelineReport = new AtomicReference<>();

  @Getter(lombok.AccessLevel.NONE)
  @Builder.Default
  private final AtomicReference<ShortCopy> shortCopy = new AtomicReference<>();

  @Getter(lombok.AccessLevel.NONE)
  @Builder.Default
  private final AtomicBoolean playbackMovedFromTheStartPosition = new AtomicBoolean();

  @Getter(lombok.AccessLevel.NONE)
  @Builder.Default
  private final AtomicReference<String> signedDecisions = new AtomicReference<>();

  // Integer.MAX_VALUE until a completed job attempt reports where the source ended.
  @Getter(lombok.AccessLevel.NONE)
  @Builder.Default
  private final AtomicInteger lastSegmentWithSourceMedia = new AtomicInteger(Integer.MAX_VALUE);

  public UUID getSessionId() {
    return registration.streamSessionId();
  }

  public Optional<SourceContainer> getSourceContainer() {
    return Optional.ofNullable(sourceContainer);
  }

  /** Empty when playback starts at the beginning of the media. */
  public Optional<Duration> getStartPosition() {
    return Optional.ofNullable(startPosition);
  }

  /**
   * The dynamic range of the video that the stream session sends. A direct-play stream session
   * sends the source's video, which keeps its compatible base as a copy does.
   */
  public VideoRange getVideoRange() {
    if (delivery == StreamDelivery.HLS) {
      return transcodeDecision.videoRange();
    }

    return mediaProbe
        .videoPlaybackFacts()
        .map(facts -> VideoRange.ofCompatibleBase(facts.dynamicRange().compatibleBase()))
        .orElse(VideoRange.SDR);
  }

  /** The image subtitle track that the stream session draws into the video, if any. */
  public Optional<BurnedInSubtitle> getBurnedInSubtitle() {
    if (delivery == StreamDelivery.DIRECT_PLAY) {
      return Optional.empty();
    }

    return transcodeDecision.burnedInSubtitle();
  }

  /**
   * The position of the image subtitle track that the stream session draws into the video, as
   * {@link MediaProbe#subtitleTrackAt} counts it; empty when the stream session draws none.
   */
  public OptionalInt getBurnedInSubtitleTrackPosition() {
    var subtitleTracks = mediaProbe.subtitleTracksInStreamOrder();
    return getBurnedInSubtitle().stream()
        .flatMapToInt(burnedIn ->
            IntStream.range(0, subtitleTracks.size())
                .filter(position -> subtitleTracks.get(position).index() == burnedIn.streamIndex()))
        .findFirst();
  }

  /**
   * Where the media the stream session delivers ends (ADR 0094). An HLS session's fixed media end,
   * such as the end of the segment holding its copied audio's last sample (ADR 0064), replaces the
   * probe's.
   */
  public Duration getMediaEnd() {
    return switch (delivery) {
      case HLS -> fixedMediaEnd.orElseGet(mediaProbe::mediaEnd);
      case DIRECT_PLAY -> mediaProbe.directPlayMediaEnd();
    };
  }

  /** The HLS rendition with this exact playlist NAME. */
  public Optional<SessionAudioDelivery.NamedAudioRendition> audioRenditionNamed(
      @NonNull String name) {
    if (delivery != StreamDelivery.HLS
        || !(transcodeDecision.audioDelivery()
            instanceof SessionAudioDelivery.Renditions renditions)) {
      return Optional.empty();
    }

    return renditions.named(mediaProbe, name);
  }

  public OptionalInt defaultAudioTrackPosition() {
    return switch (delivery) {
      case DIRECT_PLAY -> directPlayAudioTrackPosition;
      case HLS -> mediaProbe.sessionAudioTrackPosition();
    };
  }

  /** The current playlist NAME for a file audio position, when the track has a rendition. */
  public Optional<String> audioRenditionNameAt(int position) {
    if (delivery != StreamDelivery.HLS
        || !(transcodeDecision.audioDelivery()
            instanceof SessionAudioDelivery.Renditions renditions)) {
      return Optional.empty();
    }

    var stream = mediaProbe.audioStreamsInStreamOrder().get(position);
    return Optional.ofNullable(renditions.audioGroupNames(mediaProbe).get(stream.index()))
        .map(RenditionName::name);
  }

  /**
   * The audio tracks that a stream session replacing this one plays as its default track: those in
   * no audio rendition, and copyable TrueHD or DTS tracks that this one encodes (ADR 0043). Empty
   * for a direct-play session and for one that multiplexes its audio.
   */
  public List<ReplacementAudioTrack> getReplacementAudioTracks() {
    if (delivery != StreamDelivery.HLS) {
      return List.of();
    }

    return switch (transcodeDecision.audioDelivery()) {
      case SessionAudioDelivery.Renditions renditions ->
          renditions.replacementAudioTracks(mediaProbe);
      case SessionAudioDelivery.Multiplexed _ -> List.of();
    };
  }

  public boolean isOwnedBy(UUID candidateProfileId) {
    return authority.profileId().equals(candidateProfileId);
  }

  public void updatePlaybackState(int positionSeconds, PlaybackState state) {
    var reportedAt = Instant.now();
    playbackSnapshot.updateAndGet(
        current -> new PlaybackSnapshot(positionSeconds, state, reportedAt));
    latestTimelineReport.set(new TimelineReport(positionSeconds, state, reportedAt));
    var startSecond = getStartPosition().map(Duration::toSeconds).orElse(0L);
    if (positionSeconds != startSecond) {
      playbackMovedFromTheStartPosition.set(true);
    }
  }

  /**
   * Whether playback moved from the start position: the player once reported a position in a whole
   * second other than the start position's. A later report back at that second does not undo the
   * move. A stream session without a start position starts at zero.
   */
  public boolean hasPlaybackMovedFromTheStartPosition() {
    return playbackMovedFromTheStartPosition.get();
  }

  /** Empty until the player reports its timeline. */
  public Optional<TimelineReport> getLatestTimelineReport() {
    return Optional.ofNullable(latestTimelineReport.get());
  }

  public PlaybackSnapshot getPlaybackSnapshot() {
    return playbackSnapshot.get();
  }

  public Instant getLastAccessedAt() {
    return playbackSnapshot.get().accessedAt();
  }

  public void setLastAccessedAt(Instant accessedAt) {
    playbackSnapshot.updateAndGet(
        current -> new PlaybackSnapshot(current.positionSeconds(), current.state(), accessedAt));
  }

  /**
   * The signed decisions that every stream URL of the stream session carries (ADR 0119): the first
   * that {@code signing} gives, kept for the life of the stream session.
   */
  public String keepSignedDecisions(@NonNull Supplier<String> signing) {
    return signedDecisions.updateAndGet(kept -> kept == null ? signing.get() : kept);
  }

  /** Live view — reflects concurrent handle mutations; not a snapshot. */
  public Map<String, TranscodeHandle> getVariantHandles() {
    return Collections.unmodifiableMap(variantHandles);
  }

  public Optional<TranscodeHandle> getHandle() {
    return getVariantHandle(DEFAULT_VARIANT);
  }

  public void setHandle(TranscodeHandle handle) {
    variantHandles.put(DEFAULT_VARIANT, handle);
  }

  public void setVariantHandle(String variantLabel, TranscodeHandle handle) {
    variantHandles.put(variantLabel, handle);
  }

  public Optional<TranscodeHandle> getVariantHandle(String variantLabel) {
    return Optional.ofNullable(variantHandles.get(variantLabel));
  }

  public void removeVariantHandle(String variantLabel) {
    variantHandles.remove(variantLabel);
  }

  /** Each accepted attempt sets the fallback segment. */
  public void installAcceptedAttempt(
      @NonNull String variantLabel, @NonNull TranscodeHandle handle) {
    setVariantHandle(variantLabel, handle);
    setCurrentSegment(handle.startSequenceNumber());
  }

  public void suspendActiveVariants() {
    for (var entry : variantHandles.entrySet()) {
      var handle = entry.getValue();
      if (handle.status() != TranscodeStatus.ACTIVE) {
        continue;
      }

      setVariantHandle(entry.getKey(), handle.withStatus(TranscodeStatus.SUSPENDED));
    }
  }

  /**
   * Whether the stream session offers this variant: a variant of its ladder, or the default variant
   * when the session has no ladder.
   */
  public boolean offersVariant(String variantLabel) {
    if (variants.isEmpty()) {
      return DEFAULT_VARIANT.equals(variantLabel);
    }

    return variants.stream().anyMatch(variant -> variant.label().equals(variantLabel));
  }

  /** Whether the stream session serves a subtitle rendition of the track at this position. */
  public boolean servesSubtitleTrackAt(int position) {
    return subtitles.renditions().stream().anyMatch(rendition -> rendition.position() == position);
  }

  /** The stream session's subtitle rendition of the track with this number, if it serves one. */
  public Optional<SubtitleRendition> findSubtitleRendition(int trackNumber) {
    return subtitles.renditions().stream()
        .filter(rendition -> rendition.trackNumber() == trackNumber)
        .findFirst();
  }

  /**
   * The first media segment of the most recently started job attempt, or the segment at which the
   * stream session starts before any job attempt starts. The current segment of ADR 0019 falls back
   * to it until the player requests a media segment.
   */
  public int getCurrentSegment() {
    return currentSegment.get();
  }

  public void setCurrentSegment(int mediaSegmentIndex) {
    currentSegment.set(mediaSegmentIndex);
  }

  /** The encoder that every job attempt of the variant runs; empty for a copy. */
  public Optional<VariantEncoder> getVariantEncoder(String variantLabel) {
    return Optional.ofNullable(variantEncoders.get(variantLabel));
  }

  public boolean isSuspended() {
    return !variantHandles.isEmpty()
        && variantHandles.values().stream().allMatch(h -> h.status() == TranscodeStatus.SUSPENDED);
  }

  public boolean hasActiveTranscodes() {
    return variantHandles.values().stream().anyMatch(h -> h.status() == TranscodeStatus.ACTIVE);
  }

  /**
   * Where the stream session's copy ran short, once a job attempt that read the source shows it.
   */
  public Optional<ShortCopy> getShortCopy() {
    return Optional.ofNullable(shortCopy.get());
  }

  /**
   * Keeps the first short copy, because every later job attempt reads the same source. Answers
   * whether this call kept it.
   */
  public boolean tryMarkShortCopy(@NonNull ShortCopy copyThatRanShort) {
    return shortCopy.compareAndSet(null, copyThatRanShort);
  }

  /**
   * Where playback has already ended normally: a resume at or beyond the media end (ADR 0064), or a
   * copy that ran short after every source stream ended (ADR 0052).
   */
  public Optional<Duration> getNormalEnd() {
    return getShortCopy()
        .filter(ShortCopy::everySourceStreamEnded)
        .map(ShortCopy::mediaEnd)
        .or(() -> Optional.of(getMediaEnd()).filter(_ -> isFinishedResume()));
  }

  /**
   * Whether the stream session starts at or beyond its media end, so that playback has already
   * ended normally and no job attempt of the stream session runs (ADR 0064).
   */
  public boolean isFinishedResume() {
    return startsAtOrPast(getMediaEnd());
  }

  private boolean startsAtOrPast(Duration end) {
    return getStartPosition().filter(start -> start.compareTo(end) >= 0).isPresent();
  }

  /**
   * The last media segment that holds a source sample, once a completed job attempt reports that
   * the source ended before the last advertised segment (ADR 0037, early ends).
   */
  public OptionalInt getLastSegmentWithSourceMedia() {
    var last = lastSegmentWithSourceMedia.get();
    if (last == Integer.MAX_VALUE) {
      return OptionalInt.empty();
    }

    return OptionalInt.of(last);
  }

  /**
   * Keeps the earliest last segment with source media that any job attempt reports, because every
   * job attempt reads the same source.
   */
  public void markLastSegmentWithSourceMedia(int segmentIndex) {
    lastSegmentWithSourceMedia.accumulateAndGet(segmentIndex, Math::min);
  }

  public static String defaultVariant() {
    return DEFAULT_VARIANT;
  }

  public static class StreamSessionBuilder {

    /** A new start of the stream session, in place of any registration set before. */
    public StreamSessionBuilder sessionId(@NonNull UUID sessionId) {
      return registration(StreamSessionRegistration.forStartOf(sessionId));
    }
  }
}
