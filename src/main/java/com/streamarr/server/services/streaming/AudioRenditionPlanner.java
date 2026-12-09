package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.AudioTrackChannels;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.HlsAudioEncodes;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.TranscodeMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Optional;
import java.util.function.Function;
import lombok.Builder;
import lombok.NonNull;

/**
 * Plans a stream session's audio renditions when a connected worker delivers them (ADR 0043): one
 * for each audio track that is not dependent, in stream order, copied in the session's codec or
 * encoded to it. A track that ends too late for the session, or that no copy or encode in the
 * session's codec delivers, becomes a replacement audio track instead. A session with audio stays
 * multiplexed when its default track is dependent, or when the copied default track ends early and
 * the session's codec has no encode for it.
 */
final class AudioRenditionPlanner {

  private AudioRenditionPlanner() {}

  static SessionAudioDelivery plan(@NonNull AudioRenditionPlan plan) {
    if (!plan.audioRenditionsDeliverable() || plan.audioDecision().mode() == AudioMode.NONE) {
      return new SessionAudioDelivery.Multiplexed();
    }

    var source = plan.source();
    var defaultTrack = source.audioStreams().getFirst();
    var defaultRendition =
        defaultRendition(plan, source, defaultTrack)
            .map(decision -> new AudioRendition(defaultTrack.index(), decision));
    if (defaultRendition.isEmpty()) {
      return new SessionAudioDelivery.Multiplexed();
    }

    var renditions = new ArrayList<AudioRendition>();
    var replacementAudioTracks = new ArrayList<Integer>();
    for (var track : source.audioStreamsInStreamOrder()) {
      if (!isDependent(track)) {
        renditionForTrack(plan, defaultRendition.get(), track)
            .ifPresentOrElse(renditions::add, () -> replacementAudioTracks.add(track.index()));
      }
    }

    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(defaultTrack.index())
        .renditions(renditions)
        .replacementAudioTrackStreamIndexes(replacementAudioTracks)
        .build();
  }

  // Empty when the track becomes a replacement audio track instead of a rendition.
  private static Optional<AudioRendition> renditionForTrack(
      AudioRenditionPlan plan, AudioRendition defaultRendition, StreamInfo track) {
    if (track.index() == defaultRendition.streamIndex()) {
      return Optional.of(defaultRendition);
    }

    var source = plan.source();
    if (isReplacementAudioTrack(plan, track, source.audioStreams().getFirst())) {
      return Optional.empty();
    }

    return renditionOf(plan, source, track);
  }

  // Empty for a dependent default track, and for a copy of the default track that ends early when
  // no encode in the session's codec delivers it: a copy cannot carry the silence after an early
  // end.
  private static Optional<AudioDecision> defaultRendition(
      AudioRenditionPlan plan, MediaProbe source, StreamInfo defaultTrack) {
    if (isDependent(defaultTrack)) {
      return Optional.empty();
    }

    var audio = plan.audioDecision();
    if (audio.mode() != AudioMode.COPY || !source.sessionAudioEndsEarly(plan.segment())) {
      return Optional.of(audio);
    }

    return encodeInSessionCodec(plan, source, defaultTrack);
  }

  private static Optional<AudioRendition> renditionOf(
      AudioRenditionPlan plan, MediaProbe source, StreamInfo track) {
    var copy = copyOf(plan, source, track);
    if (copy.isPresent()) {
      return Optional.of(new AudioRendition(track.index(), copy.get()));
    }

    return encodeInSessionCodec(plan, source, track)
        .map(decision -> new AudioRendition(track.index(), decision));
  }

  private static Optional<AudioDecision> copyOf(
      AudioRenditionPlan plan, MediaProbe source, StreamInfo track) {
    if (track.codec().filter(plan.audioDecision().codec()::equals).isEmpty()) {
      return Optional.empty();
    }

    if (source.audioTrackEndsEarly(track, plan.segment())) {
      return Optional.empty();
    }

    return Optional.of(plan.trackAudioDecision().apply(track))
        .filter(decision -> decision.mode() == AudioMode.COPY);
  }

  // Empty for a session codec that the server does not encode in, such as Opus or ALAC, and for a
  // track whose codec the probe does not name.
  private static Optional<AudioDecision> encodeInSessionCodec(
      AudioRenditionPlan plan, MediaProbe source, StreamInfo track) {
    if (track.codec().isEmpty()) {
      return Optional.empty();
    }

    var sessionCodec = plan.audioDecision().codec();
    var channels = AudioTrackChannels.of(source.withSessionAudioStream(track));
    return switch (sessionCodec) {
      case "flac" ->
          HlsAudioEncodes.flacRenditionEncode(plan.capabilityDeclaration(), channels, track);
      case "aac", "ac3", "eac3" ->
          Optional.of(
              HlsAudioEncodes.encodeIn(plan.capabilityDeclaration(), sessionCodec, channels));
      default -> Optional.empty();
    };
  }

  // ADR 0043's two late-end rules. A track, video or default track whose end the probe does not
  // state never meets them.
  private static boolean isReplacementAudioTrack(
      AudioRenditionPlan plan, StreamInfo track, StreamInfo defaultTrack) {
    var trackEnd = track.endTime();
    var videoEnd = plan.source().videoEndTime();
    if (trackEnd.isEmpty() || videoEnd.isEmpty()) {
      return false;
    }

    if (!atLeastASegmentAfter(videoEnd.get(), trackEnd.get(), plan.segment())) {
      return false;
    }

    if (plan.transcodeMode().copiesVideo()) {
      return true;
    }

    return defaultTrack
        .endTime()
        .map(defaultEnd -> atLeastASegmentAfter(defaultEnd, trackEnd.get(), plan.segment()))
        .orElse(false);
  }

  private static boolean atLeastASegmentAfter(Duration other, Duration end, Duration segment) {
    return end.compareTo(other.plus(segment)) >= 0;
  }

  private static boolean isDependent(StreamInfo track) {
    return track.audioProperties().filter(AudioStreamProperties::dependent).isPresent();
  }

  // trackAudioDecision gives the decision that the server would make for a track as the session's
  // audio track.
  @Builder
  record AudioRenditionPlan(
      @NonNull MediaProbe source,
      @NonNull ClientCapabilityDeclaration capabilityDeclaration,
      @NonNull AudioDecision audioDecision,
      @NonNull TranscodeMode transcodeMode,
      @NonNull Duration segment,
      @NonNull Function<StreamInfo, AudioDecision> trackAudioDecision,
      boolean audioRenditionsDeliverable) {}
}
