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

  /**
   * The upload budget that a copy exceeded, so that this encode plays in its place (ADR 0104).
   * Empty for every other stream session.
   */
  @NonNull @Builder.Default
  private final Optional<UploadBudgetCause> uploadBudgetCause = Optional.empty();

  // Null for a direct-play stream session, which starts no job attempt.
  private final TranscodeDecision transcodeDecision;
  private final StreamingOptions options;
  private final Instant createdAt;
  @Builder.Default private final StreamDelivery delivery = StreamDelivery.HLS;

  /** Where playback of the stream session starts on the media timeline. */
  @Getter(lombok.AccessLevel.NONE)
  private final Duration startPosition;

  /** How the client attested that it reached the server. The default counts in the budget. */
  @NonNull @Builder.Default private final NetworkRoute networkRoute = NetworkRoute.INTERNET;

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

  // The statuses of the variants do not show this. The player can play stored segments while every
  // variant is suspended, and it can leave a stream session that has no job attempt.
  @Getter(lombok.AccessLevel.NONE)
  @Builder.Default
  private final AtomicBoolean waitsForItsPlayer = new AtomicBoolean();

  // Integer.MAX_VALUE until a completed job attempt reports where the source ended.
  @Getter(lombok.AccessLevel.NONE)
  @Builder.Default
  private final AtomicInteger lastSegmentWithSourceMedia = new AtomicInteger(Integer.MAX_VALUE);

  public UUID getStreamSessionId() {
    return registration.streamSessionId();
  }

  /** What stays true of this start until the stream session ends. */
  public StreamSessionFacts facts() {
    return StreamSessionFacts.builder()
        .registration(registration)
        .mediaProbe(mediaProbe)
        .startPosition(getStartPosition())
        .fixedMediaEnd(fixedMediaEnd)
        .uploadBudgetCause(uploadBudgetCause)
        .delivery(
            switch (delivery) {
              case HLS -> new StreamSessionFacts.Hls(transcodeDecision, variants);
              case DIRECT_PLAY -> new StreamSessionFacts.DirectPlay(directPlayAudioTrackPosition);
            })
        .subtitles(
            StreamSessionFacts.Subtitles.builder()
                .renditions(subtitles.renditions())
                .startingRendition(startingSubtitleRendition)
                .mode(subtitleMode)
                .modeAfterOff(subtitleModeAfterOff)
                .build())
        .build();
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
    return facts().burnedInSubtitle();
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

  /** Where the media the stream session delivers ends, as {@link StreamSessionFacts} says. */
  public Duration getMediaEnd() {
    return facts().mediaEnd();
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
    waitsForItsPlayer.set(false);
  }

  /** Suspends each active variant and waits for the player, also when no variant is active. */
  public void suspend() {
    for (var entry : variantHandles.entrySet()) {
      var handle = entry.getValue();
      if (handle.status() != TranscodeStatus.ACTIVE) {
        continue;
      }

      setVariantHandle(entry.getKey(), handle.withStatus(TranscodeStatus.SUSPENDED));
    }

    waitsForItsPlayer.set(true);
  }

  /** The player requested a segment, whether the server stores it or has to produce it. */
  public void playerRequestedASegment() {
    waitsForItsPlayer.set(false);
  }

  /**
   * The transcode decision that the variant's job attempts run. The variants of a copy's ladder run
   * the encode of its lower variants, and the copy runs the stream session's decision (ADR 0050).
   */
  public TranscodeDecision decisionOf(@NonNull String variantLabel) {
    if (DEFAULT_VARIANT.equals(variantLabel)) {
      return transcodeDecision;
    }

    return transcodeDecision.lowerVariantDecision().orElse(transcodeDecision);
  }

  /**
   * Whether the multivariant playlist lists the default variant beside the ladder's variants: the
   * only variant without a ladder, or a copy, which it lists first (ADR 0050).
   */
  public boolean listsDefaultVariant() {
    return variants.isEmpty() || transcodeDecision.transcodeMode().copiesVideo();
  }

  /**
   * Whether the stream session offers this variant: a variant of its ladder, or the default variant
   * when the multivariant playlist lists it.
   */
  public boolean offersVariant(String variantLabel) {
    if (DEFAULT_VARIANT.equals(variantLabel) && listsDefaultVariant()) {
      return true;
    }

    return variants.stream().anyMatch(variant -> variant.label().equals(variantLabel));
  }

  /** Whether the stream session serves a subtitle rendition of the track at this position. */
  public boolean servesSubtitleTrackAt(int position) {
    return facts().servesSubtitleTrackAt(position);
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

  /**
   * Whether a variant waits for the player to resume it and every other one waits too or failed. A
   * suspension leaves a failed variant as it is.
   */
  public boolean isSuspended() {
    var statuses = variantHandles.values().stream().map(TranscodeHandle::status).toList();
    return statuses.contains(TranscodeStatus.SUSPENDED)
        && statuses.stream()
            .allMatch(
                status -> status == TranscodeStatus.SUSPENDED || status == TranscodeStatus.FAILED);
  }

  /**
   * Whether the server suspended the stream session and its player has requested no segment since.
   * Such a stream session sends nothing and counts nothing against the upload budget (ADR 0104).
   */
  public boolean waitsForItsPlayer() {
    return waitsForItsPlayer.get();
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

  /** Where playback has already ended normally, as {@link StreamSessionFacts} says. */
  public Optional<Duration> getNormalEnd() {
    return facts().normalEnd(getShortCopy());
  }

  /** Whether playback ended before it started, as {@link StreamSessionFacts} says. */
  public boolean startsAtOrPastMediaEnd() {
    return facts().startsAtOrPastMediaEnd();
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
}
