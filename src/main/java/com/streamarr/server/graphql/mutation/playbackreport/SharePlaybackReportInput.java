package com.streamarr.server.graphql.mutation.playbackreport;

import com.streamarr.server.domain.playbackreport.PlayerFigures;
import com.streamarr.server.domain.playbackreport.PlayerHdrMode;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import lombok.Builder;

/** {@code note} and each figure are null when the client left them out. */
@Builder
public record SharePlaybackReportInput(
    String playbackSessionId,
    String streamSessionId,
    String submissionId,
    String note,
    PlayerFiguresInput player) {

  @Builder
  public record PlayerFiguresInput(
      PlayerQualityStepInput qualityStep,
      Double observedBitrate,
      Double bufferSeconds,
      Integer droppedFrames,
      Integer stalls,
      PictureSizeInput resolution,
      String videoCodec,
      PlayerHdrMode hdrMode,
      PlayerAudioInput audio,
      PlayerDisplayInput display,
      PlayerAudioOutputInput audioOutput,
      PlayerScreenInput screen,
      PlayerBrowserInput browser) {

    public PlayerFigures toFigures() {
      return PlayerFigures.builder()
          .qualityStep(Optional.ofNullable(qualityStep).map(PlayerQualityStepInput::toStep))
          .observedBitrate(optionalDouble(observedBitrate))
          .bufferSeconds(optionalDouble(bufferSeconds))
          .droppedFrames(optionalInt(droppedFrames))
          .stalls(optionalInt(stalls))
          .resolution(
              Optional.ofNullable(resolution)
                  .map(size -> new PlayerFigures.PictureSize(size.width(), size.height())))
          .videoCodec(Optional.ofNullable(videoCodec))
          .hdrMode(Optional.ofNullable(hdrMode))
          .audio(Optional.ofNullable(audio).map(PlayerAudioInput::toAudio))
          .display(Optional.ofNullable(display).map(PlayerDisplayInput::toDisplay))
          .audioOutput(Optional.ofNullable(audioOutput).map(PlayerAudioOutputInput::toOutput))
          .screen(Optional.ofNullable(screen).map(PlayerScreenInput::toScreen))
          .browser(
              Optional.ofNullable(browser)
                  .map(it -> new PlayerFigures.PlayerBrowser(it.name(), it.version())))
          .build();
    }
  }

  public record PlayerQualityStepInput(int number, int count, Integer height, int bitrate) {

    PlayerFigures.QualityStep toStep() {
      return PlayerFigures.QualityStep.builder()
          .number(number)
          .count(count)
          .height(optionalInt(height))
          .bitrate(bitrate)
          .build();
    }
  }

  public record PictureSizeInput(int width, int height) {}

  public record PlayerAudioInput(
      String codec, Integer channels, PlayerChannelLayoutInput channelLayout, Boolean dolbyAtmos) {

    PlayerFigures.PlayerAudio toAudio() {
      return PlayerFigures.PlayerAudio.builder()
          .codec(codec)
          .channels(optionalInt(channels))
          .channelLayout(Optional.ofNullable(channelLayout).map(PlayerChannelLayoutInput::toLayout))
          .dolbyAtmos(Optional.ofNullable(dolbyAtmos))
          .build();
    }
  }

  public record PlayerChannelLayoutInput(
      int floorChannels, int lowFrequencyChannels, int heightChannels) {

    PlayerFigures.PlayerChannelLayout toLayout() {
      return new PlayerFigures.PlayerChannelLayout(
          floorChannels, lowFrequencyChannels, heightChannels);
    }
  }

  @Builder
  public record PlayerDisplayInput(
      Integer width,
      Integer height,
      PlayerHdrMode hdrMode,
      Double refreshRate,
      Boolean dynamicRangeMatched,
      Boolean frameRateMatched,
      Boolean matchContentEnabled) {

    PlayerFigures.PlayerDisplay toDisplay() {
      return PlayerFigures.PlayerDisplay.builder()
          .width(optionalInt(width))
          .height(optionalInt(height))
          .hdrMode(Optional.ofNullable(hdrMode))
          .refreshRate(optionalDouble(refreshRate))
          .dynamicRangeMatched(Optional.ofNullable(dynamicRangeMatched))
          .frameRateMatched(Optional.ofNullable(frameRateMatched))
          .matchContentEnabled(Optional.ofNullable(matchContentEnabled))
          .build();
    }
  }

  public record PlayerAudioOutputInput(String route, Integer channels) {

    PlayerFigures.PlayerAudioOutput toOutput() {
      return new PlayerFigures.PlayerAudioOutput(route, optionalInt(channels));
    }
  }

  public record PlayerScreenInput(int width, int height, double pixelRatio, boolean hdr) {

    PlayerFigures.PlayerScreen toScreen() {
      return PlayerFigures.PlayerScreen.builder()
          .width(width)
          .height(height)
          .pixelRatio(pixelRatio)
          .hdr(hdr)
          .build();
    }
  }

  public record PlayerBrowserInput(String name, String version) {}

  private static OptionalDouble optionalDouble(Double value) {
    if (value == null) {
      return OptionalDouble.empty();
    }

    return OptionalDouble.of(value);
  }

  private static OptionalInt optionalInt(Integer value) {
    if (value == null) {
      return OptionalInt.empty();
    }

    return OptionalInt.of(value);
  }
}
