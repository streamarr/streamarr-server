package com.streamarr.server.services.streaming.decision;

import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioSteps;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.AudioTrackChannels;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DefaultTrackRanking;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.DynamicRangeChoice;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.EncodedPictureSizes;
import com.streamarr.server.domain.streaming.EncodedVariantRequest;
import com.streamarr.server.domain.streaming.HlsAudioEncodes;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MediaFileProbePropertyIssue;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StartTimeCorrections;
import com.streamarr.server.domain.streaming.StreamCopySegments;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.SubtitleDecision;
import com.streamarr.server.domain.streaming.SubtitleMode;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.VideoCapabilityEntry;
import com.streamarr.server.domain.streaming.VideoCapabilityEntryRefusal;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoPlaybackFacts;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.VideoStreamCopy;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.segment.CountedAudioRendition;
import com.streamarr.server.services.streaming.segment.KeyframeSegmentBoundaries;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import com.streamarr.server.services.streaming.streamcopy.CopyMediaPlaylist;
import com.streamarr.server.services.streaming.streamcopy.VideoCopyBandwidth;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class TranscodeDecisionService {

  // An encode forces one codec profile for each codec family (ADR 0013). These codec families
  // compress better than H.264, best first (ADR 0009).
  private static final List<EncodeCodecProfile> COMPRESSING_BETTER_THAN_H264 =
      List.of(
          EncodeCodecProfile.AV1_MAIN,
          EncodeCodecProfile.HEVC_MAIN_10,
          EncodeCodecProfile.HEVC_MAIN);
  private static final List<BitstreamRewrite> STRIP_HDR10_PLUS =
      List.of(BitstreamRewrite.STRIP_HDR10_PLUS);
  private static final List<BitstreamRewrite> NORMALIZE_DOLBY_VISION_RECORD =
      List.of(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
  private static final List<BitstreamRewrite> STRIP_HDR10_PLUS_AND_NORMALIZE_DOLBY_VISION_RECORD =
      List.of(BitstreamRewrite.STRIP_HDR10_PLUS, BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
  private static final List<BitstreamRewrite> CONVERT_PROFILE_7_AND_NORMALIZE_DOLBY_VISION_RECORD =
      List.of(
          BitstreamRewrite.CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1,
          BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
  private static final List<BitstreamRewrite>
      STRIP_HDR10_PLUS_CONVERT_PROFILE_7_AND_NORMALIZE_DOLBY_VISION_RECORD =
          List.of(
              BitstreamRewrite.STRIP_HDR10_PLUS,
              BitstreamRewrite.CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1,
              BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
  private static final CopyPlan STRIPPING_DOLBY_VISION =
      new CopyPlan(List.of(BitstreamRewrite.STRIP_DOLBY_VISION), Optional.empty());
  private static final CopyPlan STRIPPING_DOLBY_VISION_AND_HDR10_PLUS =
      new CopyPlan(
          List.of(BitstreamRewrite.STRIP_DOLBY_VISION, BitstreamRewrite.STRIP_HDR10_PLUS),
          Optional.empty());
  private static final String STREAM_COPY_REFUSALS_METRIC =
      "streamarr.streaming.stream_copy_refusals";

  private final StreamingProperties properties;
  private final MeterRegistry meterRegistry;

  /**
   * Whether the session direct-plays the source from its container (ADR 0045), or plays over HLS
   * and why; only a format attempt that may direct-play does, in Original. The refusals name every
   * check the file fails, and direct play, like a copy in Original, ignores the viewer's limits.
   */
  public DirectPlayChoice decideDirectPlay(@NonNull DirectPlayRequest request) {
    if (request.videoFormatConstraint() != VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE
        || request.viewerLimits().quality() != VideoQuality.ORIGINAL) {
      return new DirectPlayChoice.Refused(List.of());
    }

    var source = request.source();
    var refusals = new ArrayList<>(sourceDirectPlayRefusals(source));
    if (showsForcedSubtitles(request) && burnsInAForcedImageSubtitle(request)) {
      refusals.add(DecisionReason.FORCED_IMAGE_SUBTITLE_IN_AUDIO_LANGUAGE);
    }

    if (burnedInSubtitle(request.selectedSubtitle(), request.capabilityDeclaration()).isPresent()) {
      refusals.add(DecisionReason.IMAGE_SUBTITLE_BURNED_IN);
    }

    var container = source.sourceContainer();
    if (container.isEmpty()) {
      refusals.add(DecisionReason.SOURCE_CONTAINER_UNKNOWN);
      return new DirectPlayChoice.Refused(refusals);
    }

    var declaration = request.capabilityDeclaration();
    refusals.addAll(declaration.directPlayRefusals(source, container.get()));
    if (!canPlayTheSessionsAudioTrack(declaration, source)) {
      refusals.add(DecisionReason.DIRECT_PLAY_AUDIO_TRACK_NOT_SELECTABLE);
    }

    if (request.startsSubtitleRendition()) {
      refusals.add(DecisionReason.DIRECT_PLAY_SUBTITLE_TRACK_NOT_DRAWN);
    }

    if (!refusals.isEmpty()) {
      return new DirectPlayChoice.Refused(refusals);
    }

    return new DirectPlayChoice.Accepted(container.get(), source.sessionAudioTrackPosition());
  }

  private static boolean canPlayTheSessionsAudioTrack(
      ClientCapabilityDeclaration declaration, MediaProbe source) {
    return declaration.selectsAudioTrackInDirectPlay()
        || (source.sessionAudioTrackPosition().orElse(0) == 0
            && source.startsOnTheFirstAudioTrack());
  }

  // A player that switches audio tracks inside the file would show no forced track of the new
  // language, so a forced image track in any audio track's language rules out direct play, unless
  // the viewer named a track.
  private static boolean showsForcedSubtitles(DirectPlayRequest request) {
    return !request.namesASubtitleTrack() && request.subtitleMode() != SubtitlePreferenceMode.OFF;
  }

  // The server draws a selected image track into the video unless the client's subtitle layer
  // draws its format (ADR 0097). A selected text track burns nothing in.
  private static Optional<BurnedInSubtitle> burnedInSubtitle(
      Optional<StreamInfo> selected, ClientCapabilityDeclaration declaration) {
    return selected.flatMap(declaration::burnedInSubtitleOf);
  }

  // No player's direct play of an interlaced file was measured.
  private static List<DecisionReason> sourceDirectPlayRefusals(MediaProbe source) {
    var refusals = new ArrayList<DecisionReason>();
    if (source.isInterlaced()) {
      refusals.add(DecisionReason.SOURCE_INTERLACED);
    }

    source.videoPlaybackFacts().stream()
        .flatMap(facts -> MediaFileProbePropertyIssue.foundIn(facts.dynamicRange()).stream())
        .filter(MediaFileProbePropertyIssue::rulesOutCopy)
        .map(MediaFileProbePropertyIssue::decisionReason)
        .forEach(refusals::add);

    return refusals;
  }

  private static boolean burnsInAForcedImageSubtitle(DirectPlayRequest request) {
    return request.source().forcedImageSubtitlesInAnAudioLanguage().stream()
        .anyMatch(track -> request.capabilityDeclaration().burnedInSubtitleOf(track).isPresent());
  }

  /**
   * Copies when an HLS entry accepts the copy and the source fits the viewer's limits or no encode
   * can play it (ADR 0050), with a worker delivering any rewrite (ADR 0036); otherwise encodes in
   * the codec whose entry fits the fastest frame rate, preference breaking ties (ADR 0009, 0049).
   */
  public Optional<TranscodeDecision> decide(@NonNull TranscodeDecisionRequest request) {
    var sessionAudio = sessionAudio(request);
    var videoCopy = videoCopy(request, sessionAudio.decision());
    if (videoCopy instanceof VideoCopyChoice.Refused(_, var counted)) {
      counted.ifPresent(this::countStreamCopyRefusal);
    }

    return decision(request, sessionAudio, videoCopy);
  }

  // A preview reserves no stream session, so it counts no refusal of a video copy.
  public Optional<TranscodeDecision> preview(TranscodeDecisionRequest request) {
    var sessionAudio = sessionAudio(request);
    return decision(request, sessionAudio, videoCopy(request, sessionAudio.decision()));
  }

  private SessionAudio sessionAudio(TranscodeDecisionRequest request) {
    return request
        .chosenRendition()
        .map(rendition -> new SessionAudio(rendition.decision(), Optional.empty()))
        .orElseGet(() ->
            decideAudio(
                request.source(), request.capabilityDeclaration(), request.streamsEndingEarly()));
  }

  private Optional<TranscodeDecision> decision(
      TranscodeDecisionRequest request, SessionAudio sessionAudio, VideoCopyChoice videoCopy) {
    var source = request.source();
    var copy =
        switch (videoCopy) {
          case VideoCopyChoice.Copied copied -> Optional.of(copied);
          case VideoCopyChoice.Refused _ -> Optional.<VideoCopyChoice.Copied>empty();
        };
    boolean videoCopyable = copy.isPresent();
    var encode = videoCopyable ? Optional.<EncodeChoice>empty() : selectEncode(request);
    if (!videoCopyable && encode.isEmpty()) {
      return Optional.empty();
    }

    var encodeCodecProfile = encode.map(EncodeChoice::codecProfile);

    var audioDecision =
        copy.map(VideoCopyChoice.Copied::audio)
            .map(SteppedAudio::audio)
            .orElse(sessionAudio.decision());
    var subtitleDecision = SubtitleDecision.exclude();

    var mode = resolveTranscodeMode(videoCopyable, audioDecision, subtitleDecision);
    var copyPlan = copy.filter(_ -> mode.copiesVideo()).map(VideoCopyChoice.Copied::plan);
    var audioDelivery =
        copy.filter(_ -> mode.copiesVideo())
            .map(copied -> copied.audio().delivery())
            .orElseGet(() -> planAudioDelivery(request, audioDecision, mode));

    return Optional.of(
        TranscodeDecision.builder()
            .transcodeMode(mode)
            .videoCodecFamily(
                encodeCodecProfile
                    .map(EncodeCodecProfile::codecFamilyName)
                    .orElse(source.videoCodec()))
            .encodeCodecProfile(encodeCodecProfile)
            .audioDecision(audioDecision)
            .subtitleDecision(subtitleDecision)
            .videoSource(source.videoPlaybackFacts())
            .videoBitstreamRewrites(copyPlan.map(CopyPlan::bitstreamRewrites).orElseGet(List::of))
            .videoDolbyVisionOutput(copyPlan.flatMap(CopyPlan::dolbyVisionOutput))
            .reasons(
                afterDirectPlayRefusals(
                    request,
                    reasons(
                        withUndeclaredCodecFamily(request, videoCopy.reasons()),
                        sessionAudio,
                        copy.map(copied -> copied.audio().lowered()).orElse(false))))
            .videoCapabilityEntryRefusals(entryRefusals(request))
            .audioStreamIndex(audioStreamIndex(source, audioDecision))
            .dynamicRangeChoice(request.viewerLimits().dynamicRangeChoice())
            .softwareEncoder(
                encodeCodecProfile
                    .map(EncodeCodecProfile::codecFamilyName)
                    .filter(request::encodesInSoftware)
                    .isPresent())
            .videoEncodeFormat(encode.map(EncodeChoice::format).orElse(EncodeFormat.SDR_8_BIT))
            .assumedSourceMatrix(source.assumedSourceMatrix())
            .burnedInSubtitle(
                burnedInSubtitle(request.selectedSubtitle(), request.capabilityDeclaration()))
            .audioDelivery(audioDelivery)
            .build());
  }

  /**
   * The decision after an audio step of ADR 0050 from its step track, which caps every audio
   * rendition (ADR 0043). The decision is unchanged when the step is the step track's own audio.
   */
  public TranscodeDecision withAudioStep(
      @NonNull TranscodeDecisionRequest request,
      @NonNull TranscodeDecision decision,
      @NonNull AudioDecision audio) {
    var stepTrack = stepTrack(request, decision.audioDecision(), decision.transcodeMode());
    if (audio.equals(stepTrack.steps().sessionAudio())) {
      return decision;
    }

    var stepped = stepTrack.under(audio);
    return decision.withAudioStep(stepped.audio(), stepped.delivery());
  }

  /**
   * The cost of an audio step beside an encode's video: the largest count among the renditions that
   * the decision delivers with the step as its default track's audio (ADR 0043, 0050).
   */
  public long audioStepCost(
      @NonNull TranscodeDecisionRequest request,
      @NonNull TranscodeDecision decision,
      @NonNull AudioDecision step) {
    var stepped = withAudioStep(request, decision, step);
    return CountedAudioRendition.largestCount(
        countedRenditions(request, stepped.audioDecision(), stepped.audioDelivery()));
  }

  /**
   * The steps below the audio of a decision's step track under a maximum bitrate (ADR 0050), for an
   * encode's ladder. The first step leaves the decision's audio as it is.
   */
  public AudioSteps audioSteps(
      @NonNull TranscodeDecisionRequest request, @NonNull TranscodeDecision decision) {
    return stepTrack(request, decision.audioDecision(), decision.transcodeMode()).steps();
  }

  private AudioStepTrack stepTrack(
      TranscodeDecisionRequest request, AudioDecision sessionAudio, TranscodeMode mode) {
    return AudioStepTrack.of(
        AudioStepTrack.AudioStepPlan.builder()
            .source(request.source())
            .capabilityDeclaration(request.capabilityDeclaration())
            .segment(properties.targetSegmentDuration())
            .sessionAudio(sessionAudio)
            .delivery(planAudioDelivery(request, sessionAudio, mode))
            .deliveryOf(audio ->
                planAudioDelivery(
                    request, audio, TranscodeMode.of(mode.copiesVideo(), audio.mode())))
            .copiedBitrateKnown(trackSource -> knownCopiedBitrate(trackSource).isPresent())
            .build());
  }

  private List<CountedAudioRendition> countedRenditions(
      TranscodeDecisionRequest request, SteppedAudio audio) {
    return countedRenditions(request, audio.audio(), audio.delivery());
  }

  private List<CountedAudioRendition> countedRenditions(
      TranscodeDecisionRequest request, AudioDecision audio, SessionAudioDelivery delivery) {
    return CountedAudioRendition.delivered(
        new CountedAudioRendition(request.source(), audio, properties.targetSegmentDuration()),
        delivery);
  }

  private SessionAudioDelivery planAudioDelivery(
      TranscodeDecisionRequest request, AudioDecision audio, TranscodeMode mode) {
    var source = request.source();
    var declaration = request.capabilityDeclaration();
    return AudioRenditionPlanner.plan(
        AudioRenditionPlanner.AudioRenditionPlan.builder()
            .source(source)
            .capabilityDeclaration(declaration)
            .audioDecision(audio)
            .transcodeMode(mode)
            .segment(properties.targetSegmentDuration())
            .lastSegmentStart(defaultTrackAudio ->
                MediaSegmentTimelines.lastMediaSegmentStart(
                    request,
                    TranscodeMode.of(mode.copiesVideo(), defaultTrackAudio.mode()),
                    properties))
            .trackAudioDecision(track ->
                decideAudio(
                        source.withSessionAudioStream(track),
                        declaration,
                        request.streamsEndingEarly())
                    .decision())
            .audioRenditionsDeliverable(request.audioRenditionsDeliverable())
            .playsChosenRendition(request.chosenRendition().isPresent())
            .build());
  }

  /**
   * The request's source with the candidate whose delivery ranks best as the session's audio track
   * (ADR 0043): the copy or encode it gets as the default track, after the audio step that the
   * viewer's maximum bitrate takes beside a video copy (ADR 0050).
   */
  public MediaProbe withBestDefaultTrack(@NonNull TranscodeDecisionRequest request) {
    var source = request.source();
    var candidates = source.defaultTrackCandidates();
    if (candidates.size() < 2) {
      return source;
    }

    var fileDefaultTrack = source.defaultAudioTrack();
    var ranked =
        candidates.stream()
            .map(candidate ->
                new DefaultTrackRanking.DefaultTrackCandidate(
                    candidate,
                    deliveredAudio(
                        request.toBuilder()
                            .source(source.withSessionAudioStream(candidate))
                            .build())))
            .toList();
    return source.withSessionAudioStream(DefaultTrackRanking.best(ranked, fileDefaultTrack));
  }

  // An encoded video meets the maximum bitrate by lowering its picture before its audio, so only a
  // copy steps the audio here.
  private AudioDecision deliveredAudio(TranscodeDecisionRequest request) {
    var audio =
        decideAudio(request.source(), request.capabilityDeclaration(), request.streamsEndingEarly())
            .decision();
    if (request.videoFormatConstraint() == VideoFormatConstraint.ENCODE_ONLY) {
      return audio;
    }

    return switch (copyChoice(request, audio)) {
      case VideoCopyChoice.Copied copied -> copied.audio().audio();
      case VideoCopyChoice.Refused _ -> audio;
    };
  }

  // What each entry of the source's codec family refuses, so media info can show why the stream was
  // encoded or cut (#396): direct play first when its refusal put the file on HLS, then the best
  // copy the format attempt permits over HLS, whatever the copy rules decide.
  private static List<VideoCapabilityEntryRefusal> entryRefusals(TranscodeDecisionRequest request) {
    var source = request.source();
    var stream = VideoStreamCopy.of(source);
    if (stream.isEmpty()) {
      return List.of();
    }

    var declaration = request.capabilityDeclaration();
    var directPlay =
        source
            .sourceContainer()
            .filter(_ -> !request.directPlayRefusals().isEmpty())
            .map(container -> declaration.directPlayRefusalsByEntry(stream.get(), container))
            .orElseGet(List::of);
    var hls =
        copyPlans(stream.get()).stream()
            .filter(plan -> isPermittedBy(request.videoFormatConstraint(), plan))
            .findFirst()
            .map(plan -> stream.get().afterRewrites(plan.bitstreamRewrites()))
            .map(declaration::hlsCopyRefusalsByEntry)
            .orElseGet(List::of);
    return Stream.concat(directPlay.stream(), hls.stream()).toList();
  }

  // The decision names a codec family that no video capability entry for HLS names, even when a
  // copy rule refused the copy first (#396).
  private static List<DecisionReason> withUndeclaredCodecFamily(
      TranscodeDecisionRequest request, List<DecisionReason> videoReasons) {
    var undeclared =
        VideoStreamCopy.of(request.source())
            .filter(copy -> !request.capabilityDeclaration().namesHlsCodecFamilyOf(copy))
            .map(_ -> DecisionReason.VIDEO_CODEC_NOT_DECLARED)
            .stream();
    return Stream.concat(videoReasons.stream(), undeclared).distinct().toList();
  }

  // Every decision about the audio reads the source's first audio stream, the session's.
  private static OptionalInt audioStreamIndex(MediaProbe source, AudioDecision audio) {
    if (audio.mode() == AudioMode.NONE) {
      return OptionalInt.empty();
    }

    return source.audioStreams().stream().mapToInt(StreamInfo::index).findFirst();
  }

  // Video reasons come first. Audio that a copy lowers below the session's audio for the viewer's
  // bitrate limit names that limit beside any reason that the session's audio is encoded.
  private static List<DecisionReason> reasons(
      List<DecisionReason> videoReasons, SessionAudio sessionAudio, boolean audioLowered) {
    var reasons = new ArrayList<>(videoReasons);
    sessionAudio.encodeReason().ifPresent(reasons::add);
    if (audioLowered) {
      reasons.add(DecisionReason.AUDIO_LOWERED_FOR_BITRATE_LIMIT);
    }

    return reasons;
  }

  // Direct play and a copy can refuse for the same fact, such as an interlaced source, which the
  // decision names once.
  private static List<DecisionReason> afterDirectPlayRefusals(
      TranscodeDecisionRequest request, List<DecisionReason> decisionReasons) {
    return Stream.concat(request.directPlayRefusals().stream(), decisionReasons.stream())
        .distinct()
        .toList();
  }

  // Whether the decision copies the video, with the audio beside the copy and its plan, and why the
  // copy leaves part of the source out or why the video is not copied.
  private sealed interface VideoCopyChoice {
    List<DecisionReason> reasons();

    record Copied(SteppedAudio audio, CopyPlan plan, List<DecisionReason> reasons)
        implements VideoCopyChoice {}

    // The metric counts a refusal only when the session's own decision makes it.
    record Refused(List<DecisionReason> reasons, Optional<StreamCopyRefusal> counted)
        implements VideoCopyChoice {

      static Refused because(DecisionReason reason) {
        return uncounted(List.of(reason));
      }

      static Refused uncounted(List<DecisionReason> reasons) {
        return new Refused(reasons, Optional.empty());
      }

      static Refused counted(StreamCopyRefusal refusal) {
        return new Refused(List.of(refusal.reason()), Optional.of(refusal));
      }
    }
  }

  // The bitstream rewrites of a copy, and its Dolby Vision when the playlist describes the copy as
  // Dolby Vision.
  private record CopyPlan(
      List<BitstreamRewrite> bitstreamRewrites, Optional<DolbyVisionOutput> dolbyVisionOutput) {}

  // The session's audio, and why it is encoded when it is.
  private record SessionAudio(AudioDecision decision, Optional<DecisionReason> encodeReason) {}

  // A copy needs a source within the viewer's limits beside the first audio step that fits the
  // maximum bitrate (ADR 0050), unless no encode can play it: then it takes that step or keeps the
  // session's audio.
  private VideoCopyChoice videoCopy(TranscodeDecisionRequest request, AudioDecision sessionAudio) {
    var choice = copyChoice(request, sessionAudio);
    if (request.videoFormatConstraint() != VideoFormatConstraint.ENCODE_ONLY) {
      return choice;
    }

    // A format attempt that must encode checks the copy only to name why it was refused, so the
    // refusal is not counted. The session names why a copy that nothing refuses is encoded.
    return switch (choice) {
      case VideoCopyChoice.Refused(var reasons, _) -> VideoCopyChoice.Refused.uncounted(reasons);
      case VideoCopyChoice.Copied _ -> VideoCopyChoice.Refused.uncounted(List.of());
    };
  }

  private VideoCopyChoice copyChoice(TranscodeDecisionRequest request, AudioDecision sessionAudio) {
    // Only an encode draws on the picture, and a copy would play without the selected subtitle.
    if (burnedInSubtitle(request.selectedSubtitle(), request.capabilityDeclaration()).isPresent()) {
      return VideoCopyChoice.Refused.because(DecisionReason.IMAGE_SUBTITLE_BURNED_IN);
    }

    var source = request.source();
    var limits = request.viewerLimits();
    // A copy keeps the source's range, so SDR for an HDR source needs an encode, and without one
    // the session finds no video format rather than playing HDR (ADR 0013).
    if (!limits.allowsCopyRangeOf(source)) {
      return VideoCopyChoice.Refused.because(DecisionReason.VIEWER_CHOSE_SDR);
    }

    var stepTrack = stepTrack(request, sessionAudio, TranscodeMode.of(true, sessionAudio.mode()));
    var playlist = CopyMediaPlaylist.of(source, properties);
    var copyCost =
        VideoCopyBandwidth.copyCost(
            source, playlist, step -> countedRenditions(request, stepTrack.under(step)));
    var stepWithinMaximum = limits.audioStepBesideCopyOf(stepTrack.steps(), copyCost);
    var limitRefusals = viewerLimitRefusals(limits.allowsCopyPictureOf(source), stepWithinMaximum);
    if (!limitRefusals.isEmpty() && hasVerifiedEncodeThatTheClientPlays(request)) {
      return VideoCopyChoice.Refused.uncounted(beforeViewerLimits(request, limitRefusals));
    }

    var stepped = stepTrack.under(stepWithinMaximum.orElse(stepTrack.steps().sessionAudio()));
    var countedRenditions = countedRenditions(request, stepped);
    return switch (acceptedVideoCopyPlan(request)) {
      case PlanChoice.Refused(var reasons, var counted) ->
          new VideoCopyChoice.Refused(reasons, counted);
      case PlanChoice.Accepted(var plan, _) when !hasWorkerThatDeliversTheCopy(request, plan) ->
          VideoCopyChoice.Refused.because(DecisionReason.NO_WORKER_DELIVERS_COPY);
      case PlanChoice.Accepted _
          when VideoCopyBandwidth.exceedsSegmentCap(source, countedRenditions, playlist) ->
          VideoCopyChoice.Refused.counted(StreamCopyRefusal.EXCEEDS_SEGMENT_CAP);
      case PlanChoice.Accepted _
          when VideoCopyBandwidth.estimateExceedsSegmentCap(source, countedRenditions, playlist) ->
          VideoCopyChoice.Refused.counted(StreamCopyRefusal.ESTIMATE_EXCEEDS_SEGMENT_CAP);
      case PlanChoice.Accepted(var plan, var reasons) ->
          new VideoCopyChoice.Copied(
              stepped, withAssumedMatrixWhenSupported(request, plan), reasons);
    };
  }

  // Naming an assumed matrix is optional; every other rewrite remains required by the copy.
  private static CopyPlan withAssumedMatrixWhenSupported(
      TranscodeDecisionRequest request, CopyPlan plan) {
    var source = request.source();
    if (!"h264".equals(source.videoCodec()) || source.assumedSourceMatrix().isEmpty()) {
      return plan;
    }

    var rewrites = new ArrayList<>(plan.bitstreamRewrites());
    rewrites.add(BitstreamRewrite.NAME_ASSUMED_SOURCE_MATRIX);
    var named = new CopyPlan(List.copyOf(rewrites), plan.dolbyVisionOutput());
    return hasWorkerThatDeliversTheCopy(request, named) ? named : plan;
  }

  // A copy that the viewer's limits refuse may also be one that the source or the declaration
  // refuses, which a higher limit would not change, so those reasons come first. The stream-copy
  // refusal metric counts only the copies that the limits let through.
  private List<DecisionReason> beforeViewerLimits(
      TranscodeDecisionRequest request, List<DecisionReason> limitRefusals) {
    var reasons = new ArrayList<DecisionReason>();
    if (acceptedVideoCopyPlan(request) instanceof PlanChoice.Refused(var refused, _)) {
      reasons.addAll(refused);
    }

    reasons.addAll(limitRefusals);
    return reasons;
  }

  private static List<DecisionReason> viewerLimitRefusals(
      boolean pictureWithinLimits, Optional<AudioDecision> stepWithinMaximum) {
    var refusals = new ArrayList<DecisionReason>();
    if (!pictureWithinLimits) {
      refusals.add(DecisionReason.PICTURE_ABOVE_VIEWER_LIMIT);
    }

    if (stepWithinMaximum.isEmpty()) {
      refusals.add(DecisionReason.BITRATE_ABOVE_VIEWER_LIMIT);
    }

    return refusals;
  }

  // A worker that does not deliver a copy's planned output would fail the copy, so the client gets
  // the encode instead (ADR 0036). Busy workers count, so a lack of free slots refuses the session
  // for capacity and never turns the copy into an encode.
  private static boolean hasWorkerThatDeliversTheCopy(
      TranscodeDecisionRequest request, CopyPlan plan) {
    var plannedCopy =
        PlannedVideoOutput.StreamCopy.of(
            request.source().videoPlaybackFacts().orElseThrow(), plan.bitstreamRewrites());
    var copy = plan.dolbyVisionOutput().map(plannedCopy::withDolbyVisionOutput).orElse(plannedCopy);
    return !copy.requiresPlannedOutputSupport()
        || request.videoCopySupport().stream()
            .anyMatch(worker -> worker.deliversPlannedOutputOf(copy));
  }

  // Busy workers' encoders and the software encoders that held codec families await count, so a
  // lack of capacity never turns into a copy. Connected workers with no encoder the declaration
  // accepts are faulty; without any worker, capacity refuses the session before a copy starts.
  private static boolean hasVerifiedEncodeThatTheClientPlays(TranscodeDecisionRequest decided) {
    var request = decided.withTheAwaitedSoftwareEncoders();
    var source = request.source();
    var declaration = request.capabilityDeclaration();
    return Arrays.stream(EncodeCodecProfile.values())
        .filter(profile -> request.verifiedVideoCodecFamilies().contains(profile.codecFamilyName()))
        .anyMatch(profile ->
            encodedVariantRequest(source, profile).stream()
                .flatMap(variantRequest ->
                    encodeFormats(request, profile, request.verifiedVideoEncoders()).stream()
                        .map(format -> variantRequest.toBuilder().format(format).build()))
                .anyMatch(variantRequest -> declaration.fitHlsEncode(variantRequest).isPresent()));
  }

  private PlanChoice acceptedVideoCopyPlan(TranscodeDecisionRequest request) {
    var source = request.source();
    var choice =
        copyPlanBeforeTheKeyframeCheck(
            source, request.capabilityDeclaration(), request.videoFormatConstraint());
    if (choice instanceof PlanChoice.Refused) {
      return choice;
    }

    // A copy ends with the video, while its media playlist runs to the session's media end; an
    // encode holds the last frame up to that end (ADR 0037, early ends).
    if (source.videoEndsEarly(properties.targetSegmentDuration())
        || holdsPictureForRendition(request)) {
      return PlanChoice.Refused.because(DecisionReason.VIDEO_ENDS_EARLY);
    }

    return streamCopyRefusal(source).<PlanChoice>map(PlanChoice.Refused::counted).orElse(choice);
  }

  // An earlier default can have audio beyond the last picture. The confirmed rendition keeps
  // that playlist end, so the new video must hold its last frame through the remaining silence.
  private static boolean holdsPictureForRendition(TranscodeDecisionRequest request) {
    return request.chosenRendition().isPresent()
        && request
            .fixedMediaEnd()
            .map(request::noLaterThanTheFoundEnd)
            .filter(end -> end.compareTo(request.source().mediaEnd()) > 0)
            .isPresent();
  }

  // The copy plan that a video capability entry accepts with why it leaves part of the source out,
  // or why the copy rules or every entry refuse each plan.
  private sealed interface PlanChoice {
    record Accepted(CopyPlan plan, List<DecisionReason> reasons) implements PlanChoice {}

    record Refused(List<DecisionReason> reasons, Optional<StreamCopyRefusal> counted)
        implements PlanChoice {

      static Refused because(DecisionReason reason) {
        return uncounted(List.of(reason));
      }

      static Refused uncounted(List<DecisionReason> reasons) {
        return new Refused(reasons, Optional.empty());
      }

      static Refused counted(StreamCopyRefusal refusal) {
        return new Refused(List.of(refusal.reason()), Optional.of(refusal));
      }
    }
  }

  /**
   * Whether a video capability entry for HLS accepts a copy of the source and the copy rules allow
   * it, before the keyframe check that refuses a copy whose keyframes open no segment list.
   */
  static boolean isCopyAcceptedBeforeTheKeyframeCheck(
      MediaProbe source, ClientCapabilityDeclaration declaration) {
    return copyPlanBeforeTheKeyframeCheck(source, declaration, VideoFormatConstraint.COPY_OR_ENCODE)
        instanceof PlanChoice.Accepted;
  }

  // The first copy plan an HLS entry accepts, or why the copy rules or every entry refuse each, a
  // later plan leaving out what earlier ones were refused. Apple's HLS Authoring Specification 1.14
  // requires deinterlaced video, so an interlaced source is deinterlaced in an encode (#653).
  private static PlanChoice copyPlanBeforeTheKeyframeCheck(
      MediaProbe source,
      ClientCapabilityDeclaration declaration,
      VideoFormatConstraint constraint) {
    if (source.videoCodec() == null) {
      return PlanChoice.Refused.because(DecisionReason.VIDEO_CODEC_UNKNOWN);
    }

    var copy = VideoStreamCopy.of(source);
    var facts = source.videoPlaybackFacts();
    if (copy.isEmpty() || facts.isEmpty()) {
      return PlanChoice.Refused.because(DecisionReason.VIDEO_SOURCE_NOT_COPYABLE);
    }

    if (source.isInterlaced()) {
      return PlanChoice.Refused.because(DecisionReason.SOURCE_INTERLACED);
    }

    var ruleRefusal = InterimVideoCopyRule.copyRefusal(source.videoCodec(), facts.get());
    if (ruleRefusal.isPresent()) {
      return PlanChoice.Refused.because(ruleRefusal.get());
    }

    var plans =
        copyPlans(copy.get()).stream().filter(plan -> isPermittedBy(constraint, plan)).toList();
    for (var index = 0; index < plans.size(); index++) {
      var plan = plans.get(index);
      var entry = declaration.hlsCopyEntry(copy.get().afterRewrites(plan.bitstreamRewrites()));
      if (entry.isPresent()) {
        var refused = refusedBy(entry.get(), copy.get(), plans.subList(0, index));
        var leftOut = Stream.concat(refused.stream(), strippedWhateverTheClientDeclares(plan));
        return new PlanChoice.Accepted(plan, leftOut.toList());
      }
    }

    return plans.stream()
        .findFirst()
        .map(best -> copy.get().afterRewrites(best.bitstreamRewrites()))
        .map(declaration::hlsCopyRefusals)
        .map(PlanChoice.Refused::uncounted)
        .orElse(PlanChoice.Refused.uncounted(List.of()));
  }

  // A plan that keeps Dolby Vision strips HDR10+ whatever the client declares (ADR 0036). Every
  // other plan strips HDR10+ only after an entry refused it in the plan before.
  private static Stream<DecisionReason> strippedWhateverTheClientDeclares(CopyPlan plan) {
    if (plan.dolbyVisionOutput().isEmpty()
        || !plan.bitstreamRewrites().contains(BitstreamRewrite.STRIP_HDR10_PLUS)) {
      return Stream.empty();
    }

    return Stream.of(DecisionReason.HDR10_PLUS_STRIPPED_BESIDE_DOLBY_VISION);
  }

  // What the entry that accepts a later plan refused in the plans before it: only the dynamic-range
  // information that the later plan strips, because the plans differ in nothing else.
  private static List<DecisionReason> refusedBy(
      VideoCapabilityEntry entry, VideoStreamCopy copy, List<CopyPlan> earlierPlans) {
    return earlierPlans.stream()
        .flatMap(
            plan -> entry.hlsCopyRefusals(copy.afterRewrites(plan.bitstreamRewrites())).stream())
        .distinct()
        .toList();
  }

  // The copies the server can plan, best picture first (ADR 0013), with ADR 0091's rewrites. A
  // client declaring the base range but not the Dolby Vision or HDR10+ gets the copy with that
  // stripped.
  private static List<CopyPlan> copyPlans(VideoStreamCopy copy) {
    var hasHdr10Plus = copy.dynamicRange().hdr10Plus() == Presence.PRESENT;
    var plans = new ArrayList<>(keepingDolbyVisionPlans(copy, hasHdr10Plus));
    if (!copy.hasDolbyVisionStrippableToAnHdrBase()) {
      return plans;
    }

    plans.add(STRIPPING_DOLBY_VISION);
    if (hasHdr10Plus) {
      plans.add(STRIPPING_DOLBY_VISION_AND_HDR10_PLUS);
    }

    return plans;
  }

  // After a failed Dolby Vision copy, only the copy with Dolby Vision stripped may follow (ADR
  // 0052).
  private static boolean isPermittedBy(VideoFormatConstraint constraint, CopyPlan plan) {
    return constraint != VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE
        || plan.bitstreamRewrites().contains(BitstreamRewrite.STRIP_DOLBY_VISION);
  }

  // Dolby Vision that no capability entry can name stays in these plans, and every entry refuses
  // them.
  private static List<CopyPlan> keepingDolbyVisionPlans(
      VideoStreamCopy copy, boolean hasHdr10Plus) {
    var dolbyVisionOutput = copy.dolbyVisionOutput();
    if (dolbyVisionOutput.isPresent()) {
      return List.of(new CopyPlan(keepingDolbyVisionRewrites(hasHdr10Plus), dolbyVisionOutput));
    }

    var convertedOutput = copy.dolbyVisionOutputAfterConversionToProfile81();
    if (convertedOutput.isPresent()) {
      return List.of(new CopyPlan(convertingProfile7Rewrites(hasHdr10Plus), convertedOutput));
    }

    var passThrough = new CopyPlan(List.of(), Optional.empty());
    if (!hasHdr10Plus) {
      return List.of(passThrough);
    }

    return List.of(passThrough, new CopyPlan(STRIP_HDR10_PLUS, Optional.empty()));
  }

  private static List<BitstreamRewrite> keepingDolbyVisionRewrites(boolean hasHdr10Plus) {
    if (hasHdr10Plus) {
      return STRIP_HDR10_PLUS_AND_NORMALIZE_DOLBY_VISION_RECORD;
    }

    return NORMALIZE_DOLBY_VISION_RECORD;
  }

  private static List<BitstreamRewrite> convertingProfile7Rewrites(boolean hasHdr10Plus) {
    if (hasHdr10Plus) {
      return STRIP_HDR10_PLUS_CONVERT_PROFILE_7_AND_NORMALIZE_DOLBY_VISION_RECORD;
    }

    return CONVERT_PROFILE_7_AND_NORMALIZE_DOLBY_VISION_RECORD;
  }

  /**
   * The client's declaration, the source and the viewer's HDR choice, which together decide the
   * formats in which an encode of the source can fit the client. An empty choice permits HDR.
   */
  record EncodeFitting(
      @NonNull ClientCapabilityDeclaration declaration,
      @NonNull MediaProbe source,
      @NonNull Optional<DynamicRangeChoice> dynamicRangeChoice) {}

  /**
   * The fastest frame rate at which one entry encodes the source-sized variant in the profile and a
   * permitted format, empty when none fits. A source with no encoded variant is refused its encode
   * anyway, so only the codec profile is checked, at frame rate 0 for every family.
   */
  static OptionalDouble encodedFrameRate(EncodeFitting fitting, EncodeCodecProfile profile) {
    return permittedEncodeFormats(fitting, profile).stream()
        .map(format -> encodedFrameRate(fitting, profile, format))
        .flatMapToDouble(OptionalDouble::stream)
        .max();
  }

  /**
   * The permitted encode formats at the codec profile's fastest encoded frame rate, best first. The
   * encode takes the fastest rate first, so only these formats can win the codec profile.
   */
  static List<EncodeFormat> fastestEncodeFormats(
      EncodeFitting fitting, EncodeCodecProfile profile) {
    var fastest = encodedFrameRate(fitting, profile);
    return permittedEncodeFormats(fitting, profile).stream()
        .filter(format ->
            fastest.isPresent() && encodedFrameRate(fitting, profile, format).equals(fastest))
        .toList();
  }

  /** Whether one entry accepts an 8-bit SDR encode of the source in the codec profile. */
  public static boolean acceptsEightBitSdrEncode(
      ClientCapabilityDeclaration declaration, MediaProbe source, EncodeCodecProfile profile) {
    return encodedFrameRate(
            new EncodeFitting(declaration, source, Optional.empty()),
            profile,
            EncodeFormat.SDR_8_BIT)
        .isPresent();
  }

  // The formats an encode may write in the profile, best first: the source's PQ or HLG range (PQ
  // also for baseless Dolby Vision, which the worker reshapes), 10-bit SDR for a 10-bit SDR source,
  // then 8-bit SDR, each within the profile's bit depths (#397, #58) and the viewer's SDR choice.
  private static List<EncodeFormat> permittedEncodeFormats(
      EncodeFitting fitting, EncodeCodecProfile profile) {
    var source = fitting.source();
    var hdr =
        switch (sourceBase(source)) {
          case PQ, NONE -> Optional.of(EncodeFormat.hdr(VideoRange.PQ));
          case HLG -> Optional.of(EncodeFormat.hdr(VideoRange.HLG));
          case SDR, UNSPECIFIED -> Optional.<EncodeFormat>empty();
        };
    if (fitting.dynamicRangeChoice().filter(DynamicRangeChoice.SDR::equals).isPresent()) {
      hdr = Optional.empty();
    }

    var tenBitSdr =
        isTenBitSdr(source) ? Optional.of(EncodeFormat.SDR_10_BIT) : Optional.<EncodeFormat>empty();
    return Stream.of(hdr, tenBitSdr, Optional.of(EncodeFormat.SDR_8_BIT))
        .flatMap(Optional::stream)
        .filter(format -> profile.holdsBitDepth(format.bitDepth()))
        .toList();
  }

  private static OptionalDouble encodedFrameRate(
      EncodeFitting fitting, EncodeCodecProfile profile, EncodeFormat format) {
    var declaration = fitting.declaration();
    var variantRequest =
        encodedVariantRequest(fitting.source(), profile)
            .map(request -> request.toBuilder().format(format).build());
    if (variantRequest.isPresent()) {
      return declaration
          .fitHlsEncode(variantRequest.get())
          .map(output -> OptionalDouble.of(output.frameRate().toDouble()))
          .orElseGet(OptionalDouble::empty);
    }

    // A source without an encoded variant is refused its encode, so only 8-bit SDR stands in.
    if (format.equals(EncodeFormat.SDR_8_BIT)
        && declaresHlsCodecProfile(declaration, profile.codecProfile())) {
      return OptionalDouble.of(0);
    }

    return OptionalDouble.empty();
  }

  // Every variant of a stream session is at most the source's size, so an entry that fits the
  // source-sized variant fits every variant (ADR 0049). The variant runs at the rate the encode
  // runs at, which the deinterlacer doubles for an interlaced source (#653).
  private static Optional<EncodedVariantRequest> encodedVariantRequest(
      MediaProbe source, EncodeCodecProfile profile) {
    var picture = source.displayedSize();
    if (!EncodedPictureSizes.hasEncodablePicture(picture)) {
      return Optional.empty();
    }

    return source
        .videoPlaybackFacts()
        .flatMap(VideoPlaybackFacts::encodedFrameRate)
        .map(frameRate ->
            EncodedVariantRequest.builder()
                .codecProfile(profile)
                .source(picture)
                .bounds(EncodedPictureSizes.NO_BOUNDS)
                .frameRate(frameRate)
                .bitrate(source.bitrate())
                .build());
  }

  private static boolean declaresHlsCodecProfile(
      ClientCapabilityDeclaration declaration, VideoCodecProfile profile) {
    return hlsVideoEntries(declaration)
        .filter(entry -> entry.codecFamily() == profile.codecFamily())
        .flatMap(entry -> entry.codecProfiles().stream())
        .anyMatch(capability -> capability.profile() == profile);
  }

  private static Stream<VideoCapabilityEntry> hlsVideoEntries(
      ClientCapabilityDeclaration declaration) {
    return declaration.video().stream().filter(VideoCapabilityEntry::hls);
  }

  // A copy's segments start only at source keyframes (ADR 0093), so the video is copied only when
  // known or earlier-scanned keyframes open its segment list. Starts keep stored ticks only while
  // FFmpeg makes no start time correction, which no stored probe outcome carries yet.
  private Optional<StreamCopyRefusal> streamCopyRefusal(MediaProbe source) {
    return switch (source.keyframes()) {
      case KeyframeKnowledge.Known _, KeyframeKnowledge.PacketScanRequiredWithKeptPositions _
          when StartTimeCorrections.isCorrectedBy(source.containerFormat()) ->
          Optional.of(StreamCopyRefusal.NO_START_TIME_CORRECTION);
      case KeyframeKnowledge.Known(var positions) ->
          streamCopyRefusal(positions, MediaSegmentTimelines.of(source, properties));
      case KeyframeKnowledge.PacketScanRequiredWithKeptPositions(_, var keptPositions) ->
          streamCopyRefusal(keptPositions, MediaSegmentTimelines.of(source, properties));
      case KeyframeKnowledge.PacketScanRequired _ ->
          Optional.of(StreamCopyRefusal.PACKET_SCAN_REQUIRED);
      case KeyframeKnowledge.Unavailable _ -> Optional.of(StreamCopyRefusal.KEYFRAMES_UNAVAILABLE);
      case KeyframeKnowledge.NotReported _ -> Optional.of(StreamCopyRefusal.KEYFRAMES_NOT_REPORTED);
    };
  }

  private static Optional<StreamCopyRefusal> streamCopyRefusal(
      KeyframePositions positions, MediaSegmentTimeline.PlainGrid grid) {
    return switch (KeyframeSegmentBoundaries.forStreamCopy(
        positions, grid.targetSegmentDurationSeconds())) {
      case StreamCopySegments.Starts starts
          when grid.openedAt(positions, starts).mediaSegmentCount() == 0 ->
          Optional.of(StreamCopyRefusal.NO_OPENING_KEYFRAME);
      case StreamCopySegments.Starts _ -> Optional.empty();
      case StreamCopySegments.PresentationTimeRegressed _ ->
          Optional.of(StreamCopyRefusal.PRESENTATION_TIME_REGRESSED);
      case StreamCopySegments.PresentationTimeOutOfRange _ ->
          Optional.of(StreamCopyRefusal.PRESENTATION_TIME_OUT_OF_RANGE);
      case StreamCopySegments.DecodeTimeOutOfRange _ ->
          Optional.of(StreamCopyRefusal.DECODE_TIME_OUT_OF_RANGE);
    };
  }

  private void countStreamCopyRefusal(StreamCopyRefusal refusal) {
    Counter.builder(STREAM_COPY_REFUSALS_METRIC)
        .description(
            "Stream copies of a video codec the client plays, refused because the source's"
                + " keyframes are not known or open no segment list, a measured or estimated"
                + " segment would exceed the segment cap, or the copy could not keep the keyframes'"
                + " stored times")
        .tag("reason", refusal.name().toLowerCase(Locale.ROOT))
        .register(meterRegistry)
        .increment();
  }

  private enum StreamCopyRefusal {
    KEYFRAMES_NOT_REPORTED(DecisionReason.KEYFRAMES_UNKNOWN),
    PACKET_SCAN_REQUIRED(DecisionReason.KEYFRAMES_UNKNOWN),
    KEYFRAMES_UNAVAILABLE(DecisionReason.KEYFRAMES_UNKNOWN),
    // No keyframe presents from zero up to the media end, so no segment opens.
    NO_OPENING_KEYFRAME(DecisionReason.KEYFRAMES_TOO_SPARSE),
    PRESENTATION_TIME_REGRESSED(DecisionReason.KEYFRAME_TIMESTAMPS_INVALID),
    PRESENTATION_TIME_OUT_OF_RANGE(DecisionReason.KEYFRAME_TIMESTAMPS_INVALID),
    DECODE_TIME_OUT_OF_RANGE(DecisionReason.KEYFRAME_TIMESTAMPS_INVALID),
    // FFmpeg corrects the source's start time, and the probe stored no correction to cancel it.
    NO_START_TIME_CORRECTION(DecisionReason.START_TIME_CORRECTION_UNKNOWN),
    // A measured segment of the copy, with its audio, would exceed the segment cap (ADR 0037).
    EXCEEDS_SEGMENT_CAP(DecisionReason.SEGMENT_EXCEEDS_CAP),
    // Without a measurement of the copied video, a segment's estimate would exceed the segment cap
    // (ADR 0037).
    ESTIMATE_EXCEEDS_SEGMENT_CAP(DecisionReason.SEGMENT_EXCEEDS_CAP);

    private final DecisionReason reason;

    StreamCopyRefusal(DecisionReason reason) {
      this.reason = reason;
    }

    DecisionReason reason() {
      return reason;
    }
  }

  private static TranscodeMode resolveTranscodeMode(
      boolean videoCopyable, AudioDecision audio, SubtitleDecision subtitle) {
    boolean subtitleForcesTranscode = subtitle.mode() == SubtitleMode.BURN_IN;
    return TranscodeMode.of(videoCopyable && !subtitleForcesTranscode, audio.mode());
  }

  private SessionAudio decideAudio(
      MediaProbe source, ClientCapabilityDeclaration declaration, Set<Integer> streamsEndingEarly) {
    if (source.audioCodec() == null) {
      return new SessionAudio(AudioDecision.none(), Optional.empty());
    }

    // A copy carries every source channel, so the copy rule and the announced count use the
    // source's count. Only an encode names an output layout.
    var track = AudioTrackChannels.of(source);
    int sourceChannels = track.count();
    var sourceStream = source.audioStreams().stream().findFirst();
    // The probe names no codec string for TrueHD or DTS.
    var sourceCodecString =
        sourceStream
            .flatMap(StreamInfo::codecString)
            .or(() ->
                AudioCodec.ofProbedName(source.audioCodec()).flatMap(AudioCodec::copyCodecString));
    var copyChannelMaximum = HlsAudioEncodes.channelMaximum(declaration, source.audioCodec());
    var encodeReason =
        audioEncodeReason(copyChannelMaximum, source)
            .or(() -> audioCodecStringRefusal(source.audioCodec(), sourceCodecString))
            .or(() ->
                sourceStream.flatMap(
                    stream -> audioBlockSizeRefusal(declaration, stream, sourceChannels)))
            .or(() -> audioEndRefusal(source, streamsEndingEarly));
    if (encodeReason.isPresent()) {
      return new SessionAudio(encode(declaration, track, sourceStream), encodeReason);
    }

    var copy =
        AudioDecision.builder()
            .mode(AudioMode.COPY)
            .codec(source.audioCodec())
            .channels(sourceChannels)
            .bitrate(copiedTrackBitrate(source, sourceChannels))
            .sourceCodecString(sourceCodecString)
            .build();
    return new SessionAudio(copy, Optional.empty());
  }

  // ADR 0043: the default track that the server cannot copy becomes FLAC when an entry accepts its
  // FLAC encode, lossless or lossy alike. Otherwise ADR 0050 picks E-AC-3, AC-3 or AAC. The steps
  // below a FLAC encode are that same E-AC-3, AC-3 or AAC encode's (AudioSteps).
  private static AudioDecision encode(
      ClientCapabilityDeclaration declaration,
      AudioTrackChannels track,
      Optional<StreamInfo> sourceStream) {
    return sourceStream
        .flatMap(stream -> HlsAudioEncodes.flacEncode(declaration, track, stream))
        .orElseGet(() -> HlsAudioEncodes.forTrack(declaration, track));
  }

  // The audio steps and the encoded variants compare this bitrate with an encode's, which counts
  // no segment framing, so it counts none either.
  private long copiedTrackBitrate(MediaProbe source, int channels) {
    return knownCopiedBitrate(source)
        .orElse(AudioDecision.bitrateFor(source.audioCodec(), channels));
  }

  // A measurement holds the bytes that a copy delivers, so it comes before the probed bitrate
  // (ADR 0054).
  private OptionalLong knownCopiedBitrate(MediaProbe source) {
    var measured =
        VideoCopyBandwidth.copiedAudioBitrate(source, MediaSegmentTimelines.of(source, properties));
    if (measured.isPresent()) {
      return OptionalLong.of(measured.get());
    }

    return source.audioBitrate();
  }

  // A job's learned end can reflect a read error, so it keeps the existing padded recovery instead
  // of shortening the title as a header or scanned end does. A stream an earlier format attempt
  // copied without samples ends early whatever end the probe stored for it (ADR 0094).
  private Optional<DecisionReason> audioEndRefusal(
      MediaProbe source, Set<Integer> streamsEndingEarly) {
    if (source.sessionAudioStreamEndsEarly(streamsEndingEarly)) {
      return Optional.of(DecisionReason.AUDIO_ENDS_EARLY);
    }

    if (source.probedSessionAudioEnd().isPresent()
        || !source.sessionAudioEndsEarly(properties.targetSegmentDuration())) {
      return Optional.empty();
    }

    return Optional.of(DecisionReason.AUDIO_ENDS_EARLY);
  }

  private static Optional<DecisionReason> audioEncodeReason(
      OptionalInt copyChannelMaximum, MediaProbe source) {
    if (copyChannelMaximum.isEmpty()) {
      return Optional.of(DecisionReason.AUDIO_CODEC_NOT_DECLARED);
    }

    if (AudioTrackChannels.of(source).count() <= copyChannelMaximum.getAsInt()) {
      return Optional.empty();
    }

    if (source.audioChannels().orElse(0) <= 0) {
      return Optional.of(DecisionReason.AUDIO_CHANNELS_UNKNOWN);
    }

    return Optional.of(DecisionReason.AUDIO_CHANNELS_NOT_DECLARED);
  }

  private static Optional<DecisionReason> audioCodecStringRefusal(
      String codec, Optional<String> sourceCodecString) {
    if (sourceCodecString.isEmpty()) {
      return Optional.of(DecisionReason.AUDIO_CODEC_STRING_UNKNOWN);
    }

    if (!isCopyableAudioCodecString(codec, sourceCodecString.get())) {
      return Optional.of(DecisionReason.AUDIO_SOURCE_NOT_COPYABLE);
    }

    return Optional.empty();
  }

  // By now an entry names the codec and accepts the channels, so only a FLAC entry's minimum block
  // size can refuse the copy (ADR 0049).
  private static Optional<DecisionReason> audioBlockSizeRefusal(
      ClientCapabilityDeclaration declaration, StreamInfo stream, int channels) {
    if (declaration.acceptsHlsAudioCopy(stream, channels)) {
      return Optional.empty();
    }

    var blockSize =
        stream
            .audioProperties()
            .map(AudioStreamProperties::flacMinimumBlockSizeSamples)
            .orElseGet(OptionalInt::empty);
    if (blockSize.isEmpty()) {
      return Optional.of(DecisionReason.AUDIO_BLOCK_SIZE_UNKNOWN);
    }

    return Optional.of(DecisionReason.AUDIO_BLOCK_SIZE_NOT_DECLARED);
  }

  private static boolean isCopyableAudioCodecString(String codec, String codecString) {
    return AudioCodec.ofProbedName(codec)
        .map(declarable -> declarable.coversCodecString(codecString))
        .orElse(true);
  }

  // The fastest frame rate wins, then HDR, so an HDR source keeps its range even past H.264; then
  // 10-bit over 8-bit H.264 (decision 179) unless a hardware family comes first; then the codec
  // preference and, within a family, 10-bit SDR before 8-bit SDR.
  private static Optional<EncodeChoice> selectEncode(TranscodeDecisionRequest request) {
    return codecPreference(request).stream()
        .filter(
            profile -> request.encodableVideoCodecFamilies().contains(profile.codecFamilyName()))
        .filter(
            profile -> !request.excludedEncodeCodecFamilies().contains(profile.codecFamilyName()))
        .filter(profile ->
            request
                .softwareContinuation()
                .map(SoftwareContinuation::codecFamily)
                .map(profile.codecFamilyName()::equals)
                .orElse(true))
        .flatMap(profile -> fittingEncodes(request, profile))
        .reduce(TranscodeDecisionService::preferredEncode);
  }

  private static EncodeChoice preferredEncode(EncodeChoice preferred, EncodeChoice next) {
    var byFrameRate = Double.compare(next.frameRate(), preferred.frameRate());
    if (byFrameRate != 0) {
      return byFrameRate > 0 ? next : preferred;
    }

    if (next.format().isHdr() && !preferred.format().isHdr()) {
      return next;
    }

    if (next.format().bitDepth() > preferred.format().bitDepth()
        && preferred.codecProfile() == EncodeCodecProfile.H264_HIGH) {
      return next;
    }

    return preferred;
  }

  // Each format that an entry fits, best first: the source's HDR range, then 10-bit SDR, then 8-bit
  // SDR.
  private static Stream<EncodeChoice> fittingEncodes(
      TranscodeDecisionRequest request, EncodeCodecProfile profile) {
    var fitting = encodeFitting(request);
    return encodeFormats(request, profile, request.videoEncoders()).stream()
        .flatMap(format ->
            encodedFrameRate(fitting, profile, format).stream()
                .mapToObj(rate -> new EncodeChoice(profile, format, rate)));
  }

  private static EncodeFitting encodeFitting(TranscodeDecisionRequest request) {
    return new EncodeFitting(
        request.capabilityDeclaration(),
        request.source(),
        request.viewerLimits().dynamicRangeChoice());
  }

  // Any format beyond 8-bit SDR, and any burned-in subtitle, needs one encoder of the codec family
  // that lists every feature the encode needs. The request names the formats an encode may plan.
  private static List<EncodeFormat> encodeFormats(
      TranscodeDecisionRequest request,
      EncodeCodecProfile profile,
      List<WorkerVerifiedEncoder> encoders) {
    // A worker runs a software encode only on a software encoder of the codec family (ADR 0044),
    // so the family needs one of them even for 8-bit SDR.
    if (request.encodesInSoftware(profile.codecFamilyName())
        && !hasAnEncoderOf(profile, encoders)) {
      return List.of();
    }

    return permittedEncodeFormats(encodeFitting(request), profile).stream()
        .filter(request::mayEncode)
        .filter(format -> isWrittenByAnEncoder(encodeFeatures(request, format), profile, encoders))
        .toList();
  }

  private static boolean hasAnEncoderOf(
      EncodeCodecProfile profile, List<WorkerVerifiedEncoder> encoders) {
    return encoders.stream()
        .anyMatch(encoder -> encoder.backend().codecFamily().equals(profile.codecFamilyName()));
  }

  private static Set<VideoEncodeFeature> encodeFeatures(
      TranscodeDecisionRequest request, EncodeFormat format) {
    var burnIn =
        burnedInSubtitle(request.selectedSubtitle(), request.capabilityDeclaration())
            .map(BurnedInSubtitle::format);
    return format.encodeFeaturesFrom(sourceBase(request.source()), burnIn);
  }

  // 8-bit SDR without a burned-in subtitle needs no feature, so the encodable codec families alone
  // decide it.
  private static boolean isWrittenByAnEncoder(
      Set<VideoEncodeFeature> needed,
      EncodeCodecProfile profile,
      List<WorkerVerifiedEncoder> encoders) {
    return needed.isEmpty()
        || encoders.stream()
            .filter(encoder -> encoder.backend().codecFamily().equals(profile.codecFamilyName()))
            .anyMatch(encoder -> encoder.encodeFeatures().containsAll(needed));
  }

  private static CompatibleBase sourceBase(MediaProbe source) {
    return source
        .videoPlaybackFacts()
        .map(facts -> facts.dynamicRange().compatibleBase())
        .orElse(CompatibleBase.UNSPECIFIED);
  }

  // An HDR source that the encode tone-maps to SDR keeps 8 bits.
  private static boolean isTenBitSdr(MediaProbe source) {
    var base = sourceBase(source);
    return (base == CompatibleBase.SDR || base == CompatibleBase.UNSPECIFIED)
        && source.videoPlaybackFacts().map(facts -> facts.bitDepth().orElse(8) >= 10).orElse(false);
  }

  // The codec families that a worker encodes in hardware, then H.264, then the rest (ADR 0009). A
  // codec family that the request encodes in software counts with the rest.
  private static List<EncodeCodecProfile> codecPreference(TranscodeDecisionRequest request) {
    var hardwareEncodable = request.hardwareEncodableVideoCodecFamilies();
    var encodedInHardware =
        COMPRESSING_BETTER_THAN_H264.stream()
            .collect(
                Collectors.partitioningBy(profile ->
                    hardwareEncodable.contains(profile.codecFamilyName())
                        && !request.encodesInSoftware(profile.codecFamilyName())));
    return Stream.of(
            encodedInHardware.get(true),
            List.of(EncodeCodecProfile.H264_HIGH),
            encodedInHardware.get(false))
        .flatMap(List::stream)
        .toList();
  }

  private record EncodeChoice(
      EncodeCodecProfile codecProfile, EncodeFormat format, double frameRate) {}
}
