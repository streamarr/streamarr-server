package com.streamarr.server.services.streaming.decision;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.AudioSteps;
import com.streamarr.server.domain.streaming.AudioTrackChannels;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.HlsAudioEncodes;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.services.streaming.playlist.CountedAudioRendition;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Function;
import java.util.function.Predicate;
import lombok.Builder;
import lombok.NonNull;

/**
 * A session's step track and the audio under each of its steps (ADR 0050, #503): the track of the
 * largest audio rendition, whose step caps every rendition in the step's codec. A multiplexed
 * session, a tie that holds the default track and a copy of unknown bitrate step the default track.
 */
final class AudioStepTrack {

  private final AudioStepPlan plan;
  // Empty when the default track is the step track.
  private final OptionalInt streamIndex;
  private final AudioSteps steps;

  private AudioStepTrack(AudioStepPlan plan, OptionalInt streamIndex, AudioSteps steps) {
    this.plan = plan;
    this.streamIndex = streamIndex;
    this.steps = steps;
  }

  static AudioStepTrack of(@NonNull AudioStepPlan plan) {
    var source = plan.source();
    var declaration = plan.capabilityDeclaration();
    var streamIndex = stepTrackIndex(plan);
    if (streamIndex.isEmpty()) {
      return new AudioStepTrack(
          plan,
          streamIndex,
          AudioSteps.below(defaultTrackAudio(plan), AudioTrackChannels.of(source), declaration));
    }

    var track = trackAt(source, streamIndex.getAsInt());
    var audio = renditionAt(plan.delivery(), streamIndex.getAsInt()).orElseThrow();
    return new AudioStepTrack(
        plan,
        streamIndex,
        AudioSteps.below(
            audio, AudioTrackChannels.of(source.withSessionAudioStream(track)), declaration));
  }

  /** The steps below the step track's audio, whose first step leaves the session's audio as is. */
  AudioSteps steps() {
    return steps;
  }

  /**
   * The session's audio under the step: the default track's audio and every rendition in the step's
   * codec within its channels and bitrate, the step track's rendition being the step itself.
   */
  SteppedAudio under(@NonNull AudioDecision step) {
    if (step.equals(steps.sessionAudio())) {
      return new SteppedAudio(plan.sessionAudio(), plan.delivery(), false);
    }

    var audio = streamIndex.isEmpty() ? step : defaultTrackAudioUnder(step);
    return new SteppedAudio(audio, cappedBy(step, plan.deliveryOf().apply(audio)), true);
  }

  private AudioDecision defaultTrackAudioUnder(AudioDecision step) {
    var defaultTrack = plan.source().audioStreams().getFirst();
    return cappedBy(step, new AudioRendition(defaultTrack.index(), plan.sessionAudio()));
  }

  private SessionAudioDelivery cappedBy(AudioDecision step, SessionAudioDelivery delivery) {
    if (!(delivery
        instanceof
        SessionAudioDelivery.Renditions(
            var defaultTrack,
            var renditions,
            var replacementAudioTracks))) {
      return delivery;
    }

    var stepTrack = streamIndex.orElse(defaultTrack);
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(defaultTrack)
        .renditions(
            renditions.stream()
                .map(rendition -> steppedRendition(step, rendition, stepTrack))
                .toList())
        .replacementAudioTrackStreamIndexes(replacementAudioTracks)
        .build();
  }

  private AudioRendition steppedRendition(
      AudioDecision step, AudioRendition rendition, int stepTrack) {
    if (rendition.streamIndex() == stepTrack) {
      return new AudioRendition(stepTrack, step);
    }

    return new AudioRendition(rendition.streamIndex(), cappedBy(step, rendition));
  }

  // A track that does not fit is encoded in the step's codec within the lesser of the step's and
  // its unstepped channels and bitrate; it passes that bitrate only at the codec's lowest bitrate
  // for those channels.
  private AudioDecision cappedBy(AudioDecision step, AudioRendition rendition) {
    var decision = rendition.decision();
    var unstepped = renditionAt(plan.delivery(), rendition.streamIndex()).orElse(decision);
    var cap =
        new RenditionCap(
            Math.min(step.channels(), unstepped.channels()),
            Math.min(step.bitrate(), unstepped.bitrate()));
    if (step.codec().equals(decision.codec()) && cap.holds(decision)) {
      return decision;
    }

    var source = plan.source();
    var track = trackAt(source, rendition.streamIndex());
    var encode =
        HlsAudioEncodes.encodeIn(
            plan.capabilityDeclaration(),
            step.codec(),
            AudioTrackChannels.of(source.withSessionAudioStream(track)));
    return AudioSteps.cappedAt(
        HlsAudioEncodes.withAtMostChannels(encode, cap.channels()), cap.bitrate());
  }

  // A copied default track that ends early is delivered as an encode, which its steps start from.
  private static AudioDecision defaultTrackAudio(AudioStepPlan plan) {
    if (!(plan.delivery() instanceof SessionAudioDelivery.Renditions renditions)) {
      return plan.sessionAudio();
    }

    return renditions.defaultTrackDecision();
  }

  // The largest rendition by count; a tie that holds the default track, or a copy whose bitrate
  // the server does not know, leaves the default track as the step track.
  private static OptionalInt stepTrackIndex(AudioStepPlan plan) {
    if (!(plan.delivery() instanceof SessionAudioDelivery.Renditions renditions)
        || renditions.renditions().stream().anyMatch(rendition -> isUnknownCopy(plan, rendition))) {
      return OptionalInt.empty();
    }

    var counts =
        renditions.renditions().stream().map(rendition -> counted(plan, rendition)).toList();
    var largest = counts.stream().mapToLong(CountedRendition::count).max().orElseThrow();
    var largestTracks =
        counts.stream()
            .filter(counted -> counted.count() == largest)
            .map(counted -> counted.rendition().streamIndex())
            .toList();
    if (largestTracks.contains(renditions.defaultTrackStreamIndex())) {
      return OptionalInt.empty();
    }

    return OptionalInt.of(largestTracks.getFirst());
  }

  private static boolean isUnknownCopy(AudioStepPlan plan, AudioRendition rendition) {
    return rendition.decision().mode() == AudioMode.COPY
        && !plan.copiedBitrateKnown().test(trackSource(plan, rendition.streamIndex()));
  }

  private static CountedRendition counted(AudioStepPlan plan, AudioRendition rendition) {
    return new CountedRendition(
        rendition,
        new CountedAudioRendition(
                trackSource(plan, rendition.streamIndex()), rendition.decision(), plan.segment())
            .count());
  }

  private static MediaProbe trackSource(AudioStepPlan plan, int streamIndex) {
    var source = plan.source();
    return source.withSessionAudioStream(trackAt(source, streamIndex));
  }

  private static StreamInfo trackAt(MediaProbe source, int streamIndex) {
    return source.audioStreams().stream()
        .filter(stream -> stream.index() == streamIndex)
        .findFirst()
        .orElseThrow();
  }

  private static Optional<AudioDecision> renditionAt(
      SessionAudioDelivery delivery, int streamIndex) {
    if (!(delivery instanceof SessionAudioDelivery.Renditions renditions)) {
      return Optional.empty();
    }

    return renditions.renditions().stream()
        .filter(rendition -> rendition.streamIndex() == streamIndex)
        .map(AudioRendition::decision)
        .findFirst();
  }

  private record CountedRendition(AudioRendition rendition, long count) {}

  private record RenditionCap(int channels, long bitrate) {

    boolean holds(AudioDecision decision) {
      return decision.channels() <= channels && decision.bitrate() <= bitrate;
    }
  }

  /**
   * A session's audio before any step: its default track's audio, the delivery planned for it, how
   * a default track's audio plans the delivery again, and whether the server knows a copied track's
   * bitrate, from the probe with that track as the session's audio.
   */
  @Builder
  record AudioStepPlan(
      @NonNull MediaProbe source,
      @NonNull ClientCapabilityDeclaration capabilityDeclaration,
      @NonNull Duration segment,
      @NonNull AudioDecision sessionAudio,
      @NonNull SessionAudioDelivery delivery,
      @NonNull Function<AudioDecision, SessionAudioDelivery> deliveryOf,
      @NonNull Predicate<MediaProbe> copiedBitrateKnown) {}
}
