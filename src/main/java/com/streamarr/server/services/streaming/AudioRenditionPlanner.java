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
import java.util.function.Predicate;
import lombok.Builder;
import lombok.NonNull;

/**
 * Plans the audio renditions of a session whose worker delivers them (ADR 0043): one per track that
 * is not dependent, copied in or encoded to the session's codec, or else a replacement audio track,
 * as is a copyable TrueHD or DTS encode. The session stays multiplexed without a default rendition.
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
      if (isDependent(track)) {
        continue;
      }

      var rendition = renditionForTrack(plan, defaultRendition.get(), track);
      rendition.ifPresent(renditions::add);
      if (rendition.isEmpty() || copiesOnlyInAReplacement(plan, track, rendition.get())) {
        replacementAudioTracks.add(track.index());
      }
    }

    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(defaultTrack.index())
        .renditions(renditions)
        .replacementAudioTrackStreamIndexes(replacementAudioTracks)
        .build();
  }

  // ADR 0043: a TrueHD or DTS track that this session encodes is listed too when a session with it
  // as the default track would copy it, since no session encodes into those codecs.
  private static boolean copiesOnlyInAReplacement(
      AudioRenditionPlan plan, StreamInfo track, AudioRendition rendition) {
    var defaultTrack = plan.source().audioStreams().getFirst();
    if (track.index() == defaultTrack.index()
        || rendition.decision().mode() != AudioMode.TRANSCODE) {
      return false;
    }

    var asTheDefaultTrack = plan.trackAudioDecision().apply(track);
    if (asTheDefaultTrack.mode() != AudioMode.COPY
        || AudioDecision.deliverableCodecs().contains(asTheDefaultTrack.codec())) {
      return false;
    }

    return plan.keepsItsCopyAsTheDefaultTrack().test(track);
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

    return renditionOf(plan, defaultRendition, track);
  }

  // Empty for a dependent default track, and for a copy of the default track that runs short when
  // no encode in the session's codec delivers it: a copy cannot carry the silence after its end.
  private static Optional<AudioDecision> defaultRendition(
      AudioRenditionPlan plan, MediaProbe source, StreamInfo defaultTrack) {
    if (isDependent(defaultTrack)) {
      return Optional.empty();
    }

    var audio = plan.audioDecision();
    if (audio.mode() != AudioMode.COPY || !copyRunsShort(plan, defaultTrack, audio)) {
      return Optional.of(audio);
    }

    return encodeInSessionCodec(plan, source, defaultTrack);
  }

  private static Optional<AudioRendition> renditionOf(
      AudioRenditionPlan plan, AudioRendition defaultRendition, StreamInfo track) {
    var copy = copyOf(plan, defaultRendition, track);
    if (copy.isPresent()) {
      return Optional.of(new AudioRendition(track.index(), copy.get()));
    }

    return encodeInSessionCodec(plan, plan.source(), track)
        .map(decision -> new AudioRendition(track.index(), decision));
  }

  private static Optional<AudioDecision> copyOf(
      AudioRenditionPlan plan, AudioRendition defaultRendition, StreamInfo track) {
    if (track.codec().filter(plan.audioDecision().codec()::equals).isEmpty()) {
      return Optional.empty();
    }

    if (copyRunsShort(plan, track, defaultRendition.decision())) {
      return Optional.empty();
    }

    return Optional.of(plan.trackAudioDecision().apply(track))
        .filter(decision -> decision.mode() == AudioMode.COPY);
  }

  // The default track's rendition places the last segment: a copied default track ends the
  // session with its audio (ADR 0064), and an encoded one keeps the video's end.
  private static boolean copyRunsShort(
      AudioRenditionPlan plan, StreamInfo track, AudioDecision defaultTrackAudio) {
    return plan.source().audioTrackEndsEarly(track, plan.segment())
        || endsBeforeTheLastSegment(plan, track, defaultTrackAudio);
  }

  // A copy of a track that a scan ends at or before the last segment's start leaves an attempt
  // from there without a sample of it (ADR 0094). A track whose end no scan read stays a copy.
  private static boolean endsBeforeTheLastSegment(
      AudioRenditionPlan plan, StreamInfo track, AudioDecision defaultTrackAudio) {
    return plan.source()
        .scannedStreamEnd(track.index())
        .filter(
            end -> end.endTime().compareTo(plan.lastSegmentStart().apply(defaultTrackAudio)) <= 0)
        .isPresent();
  }

  // Empty for a track whose codec the probe does not name, for a session codec the server never
  // encodes (TrueHD, DTS), and for a FLAC or ALAC encode that no capability entry accepts or whose
  // sample rate the probe does not know.
  private static Optional<AudioDecision> encodeInSessionCodec(
      AudioRenditionPlan plan, MediaProbe source, StreamInfo track) {
    if (track.codec().isEmpty()) {
      return Optional.empty();
    }

    var sessionCodec = plan.audioDecision().codec();
    if (!AudioDecision.deliverableCodecs().contains(sessionCodec)) {
      return Optional.empty();
    }

    var channels = AudioTrackChannels.of(source.withSessionAudioStream(track));
    return switch (sessionCodec) {
      case "flac" ->
          HlsAudioEncodes.flacRenditionEncode(plan.capabilityDeclaration(), channels, track);
      case "alac" -> HlsAudioEncodes.alacEncode(plan.capabilityDeclaration(), channels, track);
      case "opus" ->
          Optional.of(HlsAudioEncodes.opusEncode(plan.capabilityDeclaration(), channels));
      default ->
          Optional.of(
              HlsAudioEncodes.encodeIn(plan.capabilityDeclaration(), sessionCodec, channels));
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

  // trackAudioDecision gives the server's decision for a track as the session's audio track, and
  // keepsItsCopyAsTheDefaultTrack whether that copy survives the viewer's maximum bitrate.
  // lastSegmentStart gives where the last media segment starts when the default track takes audio.
  @Builder
  record AudioRenditionPlan(
      @NonNull MediaProbe source,
      @NonNull ClientCapabilityDeclaration capabilityDeclaration,
      @NonNull AudioDecision audioDecision,
      @NonNull TranscodeMode transcodeMode,
      @NonNull Duration segment,
      @NonNull Function<AudioDecision, Duration> lastSegmentStart,
      @NonNull Function<StreamInfo, AudioDecision> trackAudioDecision,
      @NonNull Predicate<StreamInfo> keepsItsCopyAsTheDefaultTrack,
      boolean audioRenditionsDeliverable) {}
}
