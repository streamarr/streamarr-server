package com.streamarr.server.services.streaming;

import static com.streamarr.server.services.streaming.ProtobufEnums.fromProtobuf;
import static com.streamarr.server.services.streaming.ProtobufEnums.requiredFromProtobuf;
import static com.streamarr.server.services.streaming.ProtobufEnums.toProtobuf;

import com.streamarr.playback.v1.PlaybackDecisionProto;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.CapabilityEntryDelivery;
import com.streamarr.server.domain.streaming.ChromaSubsampling;
import com.streamarr.server.domain.streaming.ChromaticityCoordinates;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.ContentLightLevel;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionConfiguration;
import com.streamarr.server.domain.streaming.DolbyVisionEnhancementLayer;
import com.streamarr.server.domain.streaming.MasteringDisplayColorVolume;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.VideoCapabilityEntryRefusal;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoRange;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import lombok.NonNull;

/**
 * Writes a playback decision into its protobuf message and reads it back. A decision read back
 * holds every value that the decision shows. Its Dolby Vision facts beyond the declared profile,
 * level and base-layer compatibility, the enhancement layer and the observed RPU read as unknown.
 */
public final class PlaybackDecisionMessages {

  private PlaybackDecisionMessages() {}

  public static PlaybackDecisionProto.PlaybackDecision toMessage(
      @NonNull PlaybackDecision decision) {
    var message =
        PlaybackDecisionProto.PlaybackDecision.newBuilder()
            .setFormatAttempt(decision.formatAttempt())
            .setStreamSessionId(decision.streamSessionId().toString())
            .setVideo(videoDelivery(decision.video()))
            .addAllReasons(reasonMessages(decision.reasons()))
            .addAllVideoCapabilityEntryRefusals(
                decision.videoCapabilityEntryRefusals().stream()
                    .map(PlaybackDecisionMessages::refusal)
                    .toList());
    decision.audio().ifPresent(audio -> message.setAudio(audioDelivery(audio)));
    return message.build();
  }

  /**
   * @throws IllegalArgumentException when the message names a value that this server instance does
   *     not know
   */
  public static PlaybackDecision fromMessage(
      @NonNull PlaybackDecisionProto.PlaybackDecision message) {
    return PlaybackDecision.builder()
        .formatAttempt(message.getFormatAttempt())
        .streamSessionId(UUID.fromString(message.getStreamSessionId()))
        .video(videoDelivery(message.getVideo()))
        .audio(
            Optional.of(message)
                .filter(PlaybackDecisionProto.PlaybackDecision::hasAudio)
                .map(decision -> audioDelivery(decision.getAudio())))
        .reasons(reasons(message.getReasonsList()))
        .videoCapabilityEntryRefusals(
            message.getVideoCapabilityEntryRefusalsList().stream()
                .map(PlaybackDecisionMessages::refusal)
                .toList())
        .build();
  }

  private static PlaybackDecisionProto.VideoDelivery videoDelivery(
      PlaybackDecision.TrackDelivery<VideoFormat> delivery) {
    return PlaybackDecisionProto.VideoDelivery.newBuilder()
        .setDelivery(toProtobuf(delivery.delivery(), PlaybackDecisionProto.PlaybackDelivery.class))
        .setSource(videoFormat(delivery.source()))
        .setOutput(videoFormat(delivery.output()))
        .build();
  }

  private static PlaybackDecision.TrackDelivery<VideoFormat> videoDelivery(
      PlaybackDecisionProto.VideoDelivery delivery) {
    return new PlaybackDecision.TrackDelivery<>(
        requiredFromProtobuf(delivery.getDelivery(), PlaybackDelivery.class),
        videoFormat(delivery.getSource()),
        videoFormat(delivery.getOutput()));
  }

  private static PlaybackDecisionProto.AudioDelivery audioDelivery(
      PlaybackDecision.TrackDelivery<AudioFormat> delivery) {
    return PlaybackDecisionProto.AudioDelivery.newBuilder()
        .setDelivery(toProtobuf(delivery.delivery(), PlaybackDecisionProto.PlaybackDelivery.class))
        .setSource(audioFormat(delivery.source()))
        .setOutput(audioFormat(delivery.output()))
        .build();
  }

  private static PlaybackDecision.TrackDelivery<AudioFormat> audioDelivery(
      PlaybackDecisionProto.AudioDelivery delivery) {
    return new PlaybackDecision.TrackDelivery<>(
        requiredFromProtobuf(delivery.getDelivery(), PlaybackDelivery.class),
        audioFormat(delivery.getSource()),
        audioFormat(delivery.getOutput()));
  }

  private static PlaybackDecisionProto.VideoFormat videoFormat(VideoFormat format) {
    var message =
        PlaybackDecisionProto.VideoFormat.newBuilder()
            .setCodec(format.codec())
            .setWidth(format.width())
            .setHeight(format.height())
            .setVideoRange(toProtobuf(format.videoRange(), PlaybackDecisionProto.VideoRange.class))
            .setDolbyVision(format.dolbyVision());
    format.frameRate().ifPresent(message::setFrameRate);
    format.bitrate().ifPresent(message::setBitrate);
    format.details().ifPresent(details -> message.setDetails(details(details)));
    return message.build();
  }

  private static VideoFormat videoFormat(PlaybackDecisionProto.VideoFormat format) {
    return VideoFormat.builder()
        .codec(format.getCodec())
        .width(format.getWidth())
        .height(format.getHeight())
        .frameRate(
            format.hasFrameRate()
                ? OptionalDouble.of(format.getFrameRate())
                : OptionalDouble.empty())
        .bitrate(format.hasBitrate() ? OptionalLong.of(format.getBitrate()) : OptionalLong.empty())
        .videoRange(requiredFromProtobuf(format.getVideoRange(), VideoRange.class))
        .dolbyVision(format.getDolbyVision())
        .details(
            Optional.of(format)
                .filter(PlaybackDecisionProto.VideoFormat::hasDetails)
                .map(video -> details(video.getDetails())))
        .build();
  }

  private static PlaybackDecisionProto.VideoFormatDetails details(VideoFormatDetails details) {
    var range = details.dynamicRange();
    var message =
        PlaybackDecisionProto.VideoFormatDetails.newBuilder()
            .setCompatibleBase(
                toProtobuf(range.compatibleBase(), PlaybackDecisionProto.CompatibleBase.class))
            .setHdr10Plus(toProtobuf(range.hdr10Plus(), PlaybackDecisionProto.Presence.class))
            .setDolbyVision(dolbyVision(range.dolbyVision()))
            .addAllBitstreamRewrites(
                details.bitstreamRewrites().stream()
                    .map(
                        rewrite ->
                            toProtobuf(rewrite, PlaybackDecisionProto.BitstreamRewrite.class))
                    .toList());
    details
        .codecProfile()
        .ifPresent(
            profile ->
                message.setCodecProfile(
                    toProtobuf(profile, PlaybackDecisionProto.VideoCodecProfile.class)));
    details.codecLevel().ifPresent(message::setCodecLevel);
    details.bitDepth().ifPresent(message::setBitDepth);
    details
        .chromaSubsampling()
        .ifPresent(
            chroma ->
                message.setChromaSubsampling(
                    toProtobuf(chroma, PlaybackDecisionProto.ChromaSubsampling.class)));
    details.masteringDisplay().ifPresent(display -> message.setMasteringDisplay(display(display)));
    details
        .contentLightLevel()
        .ifPresent(light -> message.setContentLightLevel(contentLightLevel(light)));
    return message.build();
  }

  private static VideoFormatDetails details(PlaybackDecisionProto.VideoFormatDetails details) {
    return VideoFormatDetails.builder()
        .codecProfile(fromProtobuf(details.getCodecProfile(), VideoCodecProfile.class))
        .codecLevel(optional(details.hasCodecLevel(), details.getCodecLevel()))
        .bitDepth(optional(details.hasBitDepth(), details.getBitDepth()))
        .chromaSubsampling(fromProtobuf(details.getChromaSubsampling(), ChromaSubsampling.class))
        .dynamicRange(
            new VideoDynamicRange(
                requiredFromProtobuf(details.getCompatibleBase(), CompatibleBase.class),
                requiredFromProtobuf(details.getHdr10Plus(), Presence.class),
                dolbyVision(details.getDolbyVision())))
        .masteringDisplay(
            Optional.of(details)
                .filter(PlaybackDecisionProto.VideoFormatDetails::hasMasteringDisplay)
                .map(video -> display(video.getMasteringDisplay())))
        .contentLightLevel(
            Optional.of(details)
                .filter(PlaybackDecisionProto.VideoFormatDetails::hasContentLightLevel)
                .map(video -> contentLightLevel(video.getContentLightLevel())))
        .bitstreamRewrites(
            details.getBitstreamRewritesList().stream()
                .map(rewrite -> requiredFromProtobuf(rewrite, BitstreamRewrite.class))
                .toList())
        .build();
  }

  private static PlaybackDecisionProto.DolbyVision dolbyVision(DolbyVision dolbyVision) {
    var message = PlaybackDecisionProto.DolbyVision.newBuilder();
    return switch (dolbyVision) {
      case DolbyVision.Unspecified _ ->
          message.setPresence(PlaybackDecisionProto.Presence.PRESENCE_UNSPECIFIED).build();
      case DolbyVision.Absent _ ->
          message.setPresence(PlaybackDecisionProto.Presence.PRESENCE_ABSENT).build();
      case DolbyVision.Present present -> {
        message
            .setPresence(PlaybackDecisionProto.Presence.PRESENCE_PRESENT)
            .setEnhancementLayer(
                toProtobuf(
                    present.enhancementLayer(),
                    PlaybackDecisionProto.DolbyVisionEnhancementLayer.class))
            .setObservedRpu(
                toProtobuf(present.observedRpu(), PlaybackDecisionProto.Presence.class));
        present
            .declared()
            .ifPresent(
                declared -> {
                  declared.profile().ifPresent(message::setProfile);
                  declared.level().ifPresent(message::setLevel);
                  declared
                      .baseLayerCompatibilityId()
                      .ifPresent(message::setBaseLayerCompatibilityId);
                });
        yield message.build();
      }
    };
  }

  private static DolbyVision dolbyVision(PlaybackDecisionProto.DolbyVision message) {
    return switch (requiredFromProtobuf(message.getPresence(), Presence.class)) {
      case UNSPECIFIED -> new DolbyVision.Unspecified();
      case ABSENT -> new DolbyVision.Absent();
      case PRESENT ->
          DolbyVision.Present.builder()
              .declared(declared(message))
              .observedRpu(requiredFromProtobuf(message.getObservedRpu(), Presence.class))
              .enhancementLayer(
                  requiredFromProtobuf(
                      message.getEnhancementLayer(), DolbyVisionEnhancementLayer.class))
              .build();
    };
  }

  private static Optional<DolbyVisionConfiguration> declared(
      PlaybackDecisionProto.DolbyVision message) {
    if (!message.hasProfile() && !message.hasLevel() && !message.hasBaseLayerCompatibilityId()) {
      return Optional.empty();
    }

    return Optional.of(
        DolbyVisionConfiguration.builder()
            .profile(optional(message.hasProfile(), message.getProfile()))
            .level(optional(message.hasLevel(), message.getLevel()))
            .baseLayerCompatibilityId(
                optional(
                    message.hasBaseLayerCompatibilityId(), message.getBaseLayerCompatibilityId()))
            .build());
  }

  private static PlaybackDecisionProto.MasteringDisplay display(
      MasteringDisplayColorVolume display) {
    return PlaybackDecisionProto.MasteringDisplay.newBuilder()
        .setRed(chromaticity(display.red()))
        .setGreen(chromaticity(display.green()))
        .setBlue(chromaticity(display.blue()))
        .setWhitePoint(chromaticity(display.whitePoint()))
        .setMaxLuminance(display.maxLuminance())
        .setMinLuminance(display.minLuminance())
        .build();
  }

  private static MasteringDisplayColorVolume display(
      PlaybackDecisionProto.MasteringDisplay display) {
    return MasteringDisplayColorVolume.builder()
        .red(chromaticity(display.getRed()))
        .green(chromaticity(display.getGreen()))
        .blue(chromaticity(display.getBlue()))
        .whitePoint(chromaticity(display.getWhitePoint()))
        .maxLuminance(display.getMaxLuminance())
        .minLuminance(display.getMinLuminance())
        .build();
  }

  private static PlaybackDecisionProto.Chromaticity chromaticity(
      ChromaticityCoordinates coordinates) {
    return PlaybackDecisionProto.Chromaticity.newBuilder()
        .setX(coordinates.x())
        .setY(coordinates.y())
        .build();
  }

  private static ChromaticityCoordinates chromaticity(
      PlaybackDecisionProto.Chromaticity coordinates) {
    return new ChromaticityCoordinates(coordinates.getX(), coordinates.getY());
  }

  private static PlaybackDecisionProto.ContentLightLevel contentLightLevel(
      ContentLightLevel light) {
    return PlaybackDecisionProto.ContentLightLevel.newBuilder()
        .setMaxContentLightLevel(light.maxContentLightLevel())
        .setMaxFrameAverageLightLevel(light.maxFrameAverageLightLevel())
        .build();
  }

  private static ContentLightLevel contentLightLevel(
      PlaybackDecisionProto.ContentLightLevel light) {
    return new ContentLightLevel(
        light.getMaxContentLightLevel(), light.getMaxFrameAverageLightLevel());
  }

  private static PlaybackDecisionProto.AudioFormat audioFormat(AudioFormat format) {
    var message = PlaybackDecisionProto.AudioFormat.newBuilder().setCodec(format.codec());
    format.channels().ifPresent(message::setChannels);
    format.bitrate().ifPresent(message::setBitrate);
    return message.build();
  }

  private static AudioFormat audioFormat(PlaybackDecisionProto.AudioFormat format) {
    return AudioFormat.builder()
        .codec(format.getCodec())
        .channels(optional(format.hasChannels(), format.getChannels()))
        .bitrate(format.hasBitrate() ? OptionalLong.of(format.getBitrate()) : OptionalLong.empty())
        .build();
  }

  private static PlaybackDecisionProto.VideoCapabilityEntryRefusal refusal(
      VideoCapabilityEntryRefusal refusal) {
    return PlaybackDecisionProto.VideoCapabilityEntryRefusal.newBuilder()
        .setDelivery(
            toProtobuf(refusal.delivery(), PlaybackDecisionProto.CapabilityEntryDelivery.class))
        .setEntryPosition(refusal.entryPosition())
        .addAllReasons(reasonMessages(refusal.reasons()))
        .build();
  }

  private static VideoCapabilityEntryRefusal refusal(
      PlaybackDecisionProto.VideoCapabilityEntryRefusal refusal) {
    return new VideoCapabilityEntryRefusal(
        requiredFromProtobuf(refusal.getDelivery(), CapabilityEntryDelivery.class),
        refusal.getEntryPosition(),
        reasons(refusal.getReasonsList()));
  }

  private static List<PlaybackDecisionProto.DecisionReason> reasonMessages(
      List<DecisionReason> reasons) {
    return reasons.stream()
        .map(reason -> toProtobuf(reason, PlaybackDecisionProto.DecisionReason.class))
        .toList();
  }

  private static List<DecisionReason> reasons(List<PlaybackDecisionProto.DecisionReason> reasons) {
    return reasons.stream()
        .map(reason -> requiredFromProtobuf(reason, DecisionReason.class))
        .toList();
  }

  private static OptionalInt optional(boolean present, int value) {
    return present ? OptionalInt.of(value) : OptionalInt.empty();
  }
}
