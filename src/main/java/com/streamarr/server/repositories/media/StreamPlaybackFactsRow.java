package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.ContentLightLevel;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionConfiguration;
import com.streamarr.server.domain.streaming.DolbyVisionEnhancementLayer;
import com.streamarr.server.domain.streaming.DolbyVisionRpuHeader;
import com.streamarr.server.domain.streaming.DolbyVisionRpuPlacement;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.MasteringDisplayColorVolume;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoStreamProperties;
import com.streamarr.server.jooq.generated.tables.records.MediaFileStreamInfoRecord;
import java.time.Duration;
import java.util.OptionalInt;

// Writes the stream facts that probe versions 4, 5, 7 and 8 add into a stream row. An unspecified
// RPU sample layout and an unspecified enhancement layer are stored as NULL.
final class StreamPlaybackFactsRow {

  private StreamPlaybackFactsRow() {}

  static void set(MediaFileStreamInfoRecord row, StreamInfo stream) {
    stream.dynamicRange().ifPresent(range -> setDynamicRange(row, range));
    row.setBitDepth(nullable(stream.bitDepth()));
    row.setChromaSubsampling(stream.chromaSubsampling().map(Enum::name).orElse(null));
    row.setRotationDegrees(nullable(stream.rotationDegrees()));
    stream
        .containerCropping()
        .ifPresent(
            crop -> {
              row.setCropTop(crop.top());
              row.setCropBottom(crop.bottom());
              row.setCropLeft(crop.left());
              row.setCropRight(crop.right());
            });
    row.setCodecString(stream.codecString().orElse(null));
    row.setSampleRateHz(nullable(stream.sampleRate()));
    row.setAudioProfile(stream.audioProfile().orElse(null));
    row.setEndTimeSeconds(stream.endTime().map(Duration::getSeconds).orElse(null));
    row.setEndTimeNanos(stream.endTime().map(Duration::getNano).orElse(null));
    stream.masteringDisplay().ifPresent(display -> setMasteringDisplay(row, display));
    row.setMaxContentLightLevel(
        stream.contentLightLevel().map(ContentLightLevel::maxContentLightLevel).orElse(null));
    row.setMaxFrameAverageLightLevel(
        stream.contentLightLevel().map(ContentLightLevel::maxFrameAverageLightLevel).orElse(null));
    row.setTitle(stream.title().orElse(null));
    row.setHandlerName(stream.handlerName().orElse(null));
    row.setHearingImpaired(stream.hearingImpaired().orElse(null));
    stream.videoProperties().ifPresent(properties -> setVideoProperties(row, properties));
    row.setComment(stream.comment().orElse(null));
    stream.audioProperties().ifPresent(properties -> setAudioProperties(row, properties));
    row.setSampleEntry(stream.sampleEntry().orElse(null));
    row.setMaximumFrameRateNumerator(
        stream.maximumFrameRate().map(Fraction::numerator).orElse(null));
    row.setMaximumFrameRateDenominator(
        stream.maximumFrameRate().map(Fraction::denominator).orElse(null));
    row.setCaptionData(stream.captionData().name());
  }

  private static void setAudioProperties(
      MediaFileStreamInfoRecord row, AudioStreamProperties properties) {
    row.setChannelLayout(properties.channelLayout().orElse(null));
    row.setSampleFormat(properties.sampleFormat().orElse(null));
    row.setVisualImpaired(properties.visualImpaired());
    row.setDescriptions(properties.descriptions());
    row.setOriginal(properties.original());
    row.setDub(properties.dub());
    row.setCleanEffects(properties.cleanEffects());
    row.setDependent(properties.dependent());
    row.setFlacMinimumBlockSizeSamples(nullable(properties.flacMinimumBlockSizeSamples()));
  }

  private static void setVideoProperties(
      MediaFileStreamInfoRecord row, VideoStreamProperties properties) {
    row.setCodecProfile(properties.codecProfile().map(Enum::name).orElse(null));
    row.setCodecLevel(nullable(properties.codecLevel()));
    row.setCodecTier(properties.codecTier().map(Enum::name).orElse(null));
    row.setColorPrimaries(properties.colorPrimaries().map(Enum::name).orElse(null));
    row.setTransferCharacteristics(
        properties.transferCharacteristics().map(Enum::name).orElse(null));
    row.setMatrixCoefficients(properties.matrixCoefficients().map(Enum::name).orElse(null));
    row.setColorRange(properties.colorRange().map(Enum::name).orElse(null));
    row.setFirstFramesRead(properties.firstFramesRead());
    row.setMasteringDisplayOmitted(properties.masteringDisplayOmitted());
    row.setContentLightLevelOmitted(properties.contentLightLevelOmitted());
    row.setFirstPacketsCarryPresentationTimes(
        properties.firstPacketsCarryPresentationTimes().orElse(null));
    row.setCopyKeepsPacketBytes(properties.copyKeepsPacketBytes().orElse(null));
  }

  private static void setMasteringDisplay(
      MediaFileStreamInfoRecord row, MasteringDisplayColorVolume display) {
    row.setMasteringRedX(display.red().x());
    row.setMasteringRedY(display.red().y());
    row.setMasteringGreenX(display.green().x());
    row.setMasteringGreenY(display.green().y());
    row.setMasteringBlueX(display.blue().x());
    row.setMasteringBlueY(display.blue().y());
    row.setMasteringWhitePointX(display.whitePoint().x());
    row.setMasteringWhitePointY(display.whitePoint().y());
    row.setMasteringMaxLuminance(display.maxLuminance());
    row.setMasteringMinLuminance(display.minLuminance());
  }

  private static void setDynamicRange(MediaFileStreamInfoRecord row, VideoDynamicRange range) {
    row.setDynamicRangeCompatibleBase(range.compatibleBase().name());
    row.setHdr10Plus(range.hdr10Plus().name());
    switch (range.dolbyVision()) {
      case DolbyVision.Unspecified _ -> row.setDolbyVision(Presence.UNSPECIFIED.name());
      case DolbyVision.Absent _ -> row.setDolbyVision(Presence.ABSENT.name());
      case DolbyVision.Present present -> setDolbyVisionPresent(row, present);
    }
  }

  private static void setDolbyVisionPresent(
      MediaFileStreamInfoRecord row, DolbyVision.Present present) {
    row.setDolbyVision(Presence.PRESENT.name());
    row.setDolbyVisionObservedRpu(present.observedRpu().name());
    present.declared().ifPresent(configuration -> setDolbyVisionRecord(row, configuration));
    present.firstRpuHeader().ifPresent(header -> setFirstRpuHeader(row, header));
    if (present.rpuPlacement() != DolbyVisionRpuPlacement.UNSPECIFIED) {
      row.setDolbyVisionRpuPlacement(present.rpuPlacement().name());
    }

    if (present.enhancementLayer() != DolbyVisionEnhancementLayer.UNSPECIFIED) {
      row.setRpuEnhancementLayer(present.enhancementLayer().name());
    }

    present
        .rpuContentLightLevel()
        .ifPresent(
            level -> {
              row.setRpuMaxContentLightLevel(level.maxContentLightLevel());
              row.setRpuMaxFrameAverageLightLevel(level.maxFrameAverageLightLevel());
            });
  }

  private static void setFirstRpuHeader(
      MediaFileStreamInfoRecord row, DolbyVisionRpuHeader header) {
    row.setFirstRpuVdrRpuProfile(header.vdrRpuProfile());
    row.setFirstRpuBaseLayerFullRange(header.baseLayerFullRange());
    row.setFirstRpuEnhancementLayerSpatialResamplingFilter(
        header.enhancementLayerSpatialResamplingFilter());
    row.setFirstRpuDisableResidual(header.disableResidual());
    row.setFirstRpuVdrBitDepth(header.vdrBitDepth());
  }

  private static void setDolbyVisionRecord(
      MediaFileStreamInfoRecord row, DolbyVisionConfiguration configuration) {
    row.setDolbyVisionProfile(nullable(configuration.profile()));
    row.setDolbyVisionLevel(nullable(configuration.level()));
    row.setDolbyVisionBaseLayerCompatibilityId(nullable(configuration.baseLayerCompatibilityId()));
    row.setDolbyVisionBaseLayer(configuration.baseLayer());
    row.setDolbyVisionEnhancementLayer(configuration.enhancementLayer());
    row.setDolbyVisionRpu(configuration.rpu());
  }

  private static Integer nullable(OptionalInt value) {
    return value.isPresent() ? value.getAsInt() : null;
  }
}
