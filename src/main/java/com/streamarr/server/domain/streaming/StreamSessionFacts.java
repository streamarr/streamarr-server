package com.streamarr.server.domain.streaming;

import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * What stays true of one start of a stream session until it ends, so a decision that reads only
 * these facts gives the same answer whenever it runs.
 */
@Builder
public record StreamSessionFacts(
    @NonNull StreamSessionRegistration registration,
    @NonNull MediaProbe mediaProbe,
    @NonNull Optional<Duration> startPosition,
    @NonNull Optional<Duration> fixedMediaEnd,
    @NonNull Optional<UploadBudgetCause> uploadBudgetCause,
    @NonNull Delivery delivery,
    @NonNull Subtitles subtitles) {

  /** How the stream session sends the media. */
  public sealed interface Delivery {}

  /**
   * It sends the source file itself (ADR 0045), so it holds no transcode decision. Its player
   * selects the audio track at {@code audioTrackPosition}, or none in a file without audio.
   */
  public record DirectPlay(@NonNull OptionalInt audioTrackPosition) implements Delivery {}

  /** It sends what {@code transcodeDecision} says, and an encode in each of the variants. */
  public record Hls(
      @NonNull TranscodeDecision transcodeDecision, @NonNull List<QualityVariant> variants)
      implements Delivery {

    public Hls {
      variants = List.copyOf(variants);
    }
  }

  /**
   * The renditions that it serves, the one that playback starts on, and the subtitle modes that
   * applied at its start and apply once the viewer turns subtitles off (ADR 0096).
   */
  @Builder
  public record Subtitles(
      @NonNull List<SubtitleRendition> renditions,
      @NonNull Optional<SubtitleRendition> startingRendition,
      @NonNull SubtitlePreferenceMode mode,
      @NonNull SubtitlePreferenceMode modeAfterOff) {

    public Subtitles {
      renditions = List.copyOf(renditions);
    }
  }

  public UUID streamSessionId() {
    return registration.streamSessionId();
  }

  /**
   * Where the media the stream session delivers ends (ADR 0094). An HLS session's fixed media end,
   * such as the end of the segment holding its copied audio's last sample (ADR 0064), replaces the
   * probe's.
   */
  public Duration mediaEnd() {
    return switch (delivery) {
      case Hls _ -> fixedMediaEnd.orElseGet(mediaProbe::mediaEnd);
      case DirectPlay _ -> mediaProbe.directPlayMediaEnd();
    };
  }

  /**
   * Whether it starts at or beyond its media end, so that playback has already ended normally and
   * no job attempt of it runs (ADR 0064).
   */
  public boolean startsAtOrPastMediaEnd() {
    return startPosition.filter(start -> start.compareTo(mediaEnd()) >= 0).isPresent();
  }

  /**
   * Where playback has already ended normally: where its {@code shortCopy} ended after every source
   * stream (ADR 0052), or at its media end when it starts there (ADR 0064).
   */
  public Optional<Duration> normalEnd(@NonNull Optional<ShortCopy> shortCopy) {
    return shortCopy
        .filter(ShortCopy::everySourceStreamEnded)
        .map(ShortCopy::mediaEnd)
        .or(() -> Optional.of(mediaEnd()).filter(_ -> startsAtOrPastMediaEnd()));
  }

  /** The image subtitle track that it draws into the video, if any. */
  public Optional<BurnedInSubtitle> burnedInSubtitle() {
    return switch (delivery) {
      case Hls(var decision, _) -> decision.burnedInSubtitle();
      case DirectPlay _ -> Optional.empty();
    };
  }

  /** Whether it serves a subtitle rendition of the track at this position. */
  public boolean servesSubtitleTrackAt(int position) {
    return subtitles.renditions().stream().anyMatch(rendition -> rendition.position() == position);
  }

  /** The encode of this variant when it is a lower variant beside a copy (ADR 0050). */
  public Optional<LowerVariantEncode> lowerVariantEncodeOf(@NonNull String variantLabel) {
    return StreamSession.defaultVariant().equals(variantLabel)
        ? Optional.empty()
        : lowerVariantEncode();
  }

  /** The encode of the lower variants beside a copy, or empty when it lists none (ADR 0050). */
  public Optional<LowerVariantEncode> lowerVariantEncode() {
    return delivery instanceof Hls(var decision, _)
        ? decision.lowerVariantEncode()
        : Optional.empty();
  }

  /** Its audio renditions, or empty for direct play and for multiplexed audio. */
  public Optional<SessionAudioDelivery.Renditions> audioRenditions() {
    if (delivery instanceof Hls(var decision, _)
        && decision.audioDelivery() instanceof SessionAudioDelivery.Renditions renditions) {
      return Optional.of(renditions);
    }

    return Optional.empty();
  }

  /** The audio rendition with this exact playlist NAME. */
  public Optional<SessionAudioDelivery.NamedAudioRendition> audioRenditionNamed(
      @NonNull String name) {
    return audioRenditions().flatMap(renditions -> renditions.named(mediaProbe, name));
  }

  /**
   * The audio tracks that a stream session replacing this one plays as its default track: those in
   * no audio rendition, and copyable TrueHD or DTS tracks that this one encodes (ADR 0043).
   */
  public List<ReplacementAudioTrack> replacementAudioTracks() {
    return audioRenditions()
        .map(renditions -> renditions.replacementAudioTracks(mediaProbe))
        .orElseGet(List::of);
  }
}
