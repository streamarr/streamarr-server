package com.streamarr.server.repositories.playbackreport;

import com.streamarr.server.domain.playbackreport.PlayerFigures;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PictureSize;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerAudio;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerAudioOutput;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerBrowser;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerChannelLayout;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerDisplay;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerScreen;
import com.streamarr.server.domain.playbackreport.PlayerFigures.QualityStep;
import com.streamarr.server.domain.playbackreport.PlayerHdrMode;
import com.streamarr.server.jooq.generated.tables.records.PlaybackReportRecord;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * The player's figures in a report's columns: null for each figure that the player did not know.
 */
final class PlaybackReportColumns {

  private static final PlayerDisplay UNKNOWN_DISPLAY =
      PlayerDisplay.builder()
          .width(OptionalInt.empty())
          .height(OptionalInt.empty())
          .hdrMode(Optional.empty())
          .refreshRate(OptionalDouble.empty())
          .dynamicRangeMatched(Optional.empty())
          .frameRateMatched(Optional.empty())
          .matchContentEnabled(Optional.empty())
          .build();

  private PlaybackReportColumns() {}

  static void write(PlaybackReportRecord row, PlayerFigures figures) {
    row.setObservedBitrate(nullable(figures.observedBitrate()));
    row.setBufferSeconds(nullable(figures.bufferSeconds()));
    row.setDroppedFrames(nullable(figures.droppedFrames()));
    row.setStalls(nullable(figures.stalls()));
    row.setVideoCodec(figures.videoCodec().orElse(null));
    row.setHdrMode(figures.hdrMode().map(Enum::name).orElse(null));
    figures
        .qualityStep()
        .ifPresent(step -> {
          row.setQualityStepNumber(step.number());
          row.setQualityStepCount(step.count());
          row.setQualityStepHeight(nullable(step.height()));
          row.setQualityStepBitrate(step.bitrate());
        });
    figures
        .resolution()
        .ifPresent(size -> {
          row.setResolutionWidth(size.width());
          row.setResolutionHeight(size.height());
        });
    figures.audio().ifPresent(audio -> writeAudio(row, audio));
    figures.display().ifPresent(display -> writeDisplay(row, display));
    figures
        .audioOutput()
        .ifPresent(output -> {
          row.setAudioOutputRoute(output.route());
          row.setAudioOutputChannels(nullable(output.channels()));
        });
    figures
        .screen()
        .ifPresent(screen -> {
          row.setScreenWidth(screen.width());
          row.setScreenHeight(screen.height());
          row.setScreenPixelRatio(screen.pixelRatio());
          row.setScreenHdr(screen.hdr());
        });
    figures
        .browser()
        .ifPresent(browser -> {
          row.setBrowserName(browser.name());
          row.setBrowserVersion(browser.version());
        });
  }

  private static void writeAudio(PlaybackReportRecord row, PlayerAudio audio) {
    row.setAudioCodec(audio.codec());
    row.setAudioChannels(nullable(audio.channels()));
    row.setAudioDolbyAtmos(audio.dolbyAtmos().orElse(null));
    audio
        .channelLayout()
        .ifPresent(layout -> {
          row.setAudioFloorChannels(layout.floorChannels());
          row.setAudioLowFrequencyChannels(layout.lowFrequencyChannels());
          row.setAudioHeightChannels(layout.heightChannels());
        });
  }

  private static void writeDisplay(PlaybackReportRecord row, PlayerDisplay display) {
    row.setDisplayWidth(nullable(display.width()));
    row.setDisplayHeight(nullable(display.height()));
    row.setDisplayHdrMode(display.hdrMode().map(Enum::name).orElse(null));
    row.setDisplayRefreshRate(nullable(display.refreshRate()));
    row.setDisplayDynamicRangeMatched(display.dynamicRangeMatched().orElse(null));
    row.setDisplayFrameRateMatched(display.frameRateMatched().orElse(null));
    row.setDisplayMatchContentEnabled(display.matchContentEnabled().orElse(null));
  }

  // The migration's checks keep the required columns of each group null together.
  static PlayerFigures read(PlaybackReportRecord row) {
    return PlayerFigures.builder()
        .qualityStep(Optional.ofNullable(row.getQualityStepNumber()).map(_ -> qualityStep(row)))
        .observedBitrate(optional(row.getObservedBitrate()))
        .bufferSeconds(optional(row.getBufferSeconds()))
        .droppedFrames(optional(row.getDroppedFrames()))
        .stalls(optional(row.getStalls()))
        .resolution(
            Optional.ofNullable(row.getResolutionWidth())
                .map(width -> new PictureSize(width, row.getResolutionHeight())))
        .videoCodec(Optional.ofNullable(row.getVideoCodec()))
        .hdrMode(Optional.ofNullable(row.getHdrMode()).map(PlayerHdrMode::valueOf))
        .audio(Optional.ofNullable(row.getAudioCodec()).map(_ -> audio(row)))
        // A display whose every figure is unknown reads as no display.
        .display(Optional.of(display(row)).filter(display -> !display.equals(UNKNOWN_DISPLAY)))
        .audioOutput(
            Optional.ofNullable(row.getAudioOutputRoute())
                .map(route -> new PlayerAudioOutput(route, optional(row.getAudioOutputChannels()))))
        .screen(Optional.ofNullable(row.getScreenWidth()).map(_ -> screen(row)))
        .browser(
            Optional.ofNullable(row.getBrowserName())
                .map(name -> new PlayerBrowser(name, row.getBrowserVersion())))
        .build();
  }

  private static QualityStep qualityStep(PlaybackReportRecord row) {
    return QualityStep.builder()
        .number(row.getQualityStepNumber())
        .count(row.getQualityStepCount())
        .height(optional(row.getQualityStepHeight()))
        .bitrate(row.getQualityStepBitrate())
        .build();
  }

  private static PlayerAudio audio(PlaybackReportRecord row) {
    return PlayerAudio.builder()
        .codec(row.getAudioCodec())
        .channels(optional(row.getAudioChannels()))
        .channelLayout(
            Optional.ofNullable(row.getAudioFloorChannels())
                .map(floor ->
                    new PlayerChannelLayout(
                        floor, row.getAudioLowFrequencyChannels(), row.getAudioHeightChannels())))
        .dolbyAtmos(Optional.ofNullable(row.getAudioDolbyAtmos()))
        .build();
  }

  private static PlayerDisplay display(PlaybackReportRecord row) {
    return PlayerDisplay.builder()
        .width(optional(row.getDisplayWidth()))
        .height(optional(row.getDisplayHeight()))
        .hdrMode(Optional.ofNullable(row.getDisplayHdrMode()).map(PlayerHdrMode::valueOf))
        .refreshRate(optional(row.getDisplayRefreshRate()))
        .dynamicRangeMatched(Optional.ofNullable(row.getDisplayDynamicRangeMatched()))
        .frameRateMatched(Optional.ofNullable(row.getDisplayFrameRateMatched()))
        .matchContentEnabled(Optional.ofNullable(row.getDisplayMatchContentEnabled()))
        .build();
  }

  private static PlayerScreen screen(PlaybackReportRecord row) {
    return PlayerScreen.builder()
        .width(row.getScreenWidth())
        .height(row.getScreenHeight())
        .pixelRatio(row.getScreenPixelRatio())
        .hdr(row.getScreenHdr())
        .build();
  }

  private static OptionalInt optional(Integer value) {
    return value == null ? OptionalInt.empty() : OptionalInt.of(value);
  }

  private static OptionalDouble optional(Double value) {
    return value == null ? OptionalDouble.empty() : OptionalDouble.of(value);
  }

  private static Integer nullable(OptionalInt value) {
    return value.isPresent() ? value.getAsInt() : null;
  }

  private static Double nullable(OptionalDouble value) {
    return value.isPresent() ? value.getAsDouble() : null;
  }
}
