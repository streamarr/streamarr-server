package com.streamarr.server.services.playbackreport;

import com.streamarr.server.domain.playbackreport.PlayerFigures;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerAudio;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerAudioOutput;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerBrowser;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerChannelLayout;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerDisplay;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerScreen;
import com.streamarr.server.domain.playbackreport.PlayerFigures.QualityStep;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.stream.IntStream;

/** Names each player figure whose value no player reports. */
final class PlayerFiguresCheck {

  /** The longest text, in Unicode code points, that a figure such as a codec name holds. */
  private static final int MAXIMUM_TEXT_LENGTH = 64;

  private PlayerFiguresCheck() {}

  static List<PlayerFigure> invalidFigures(PlayerFigures figures) {
    return Arrays.stream(PlayerFigure.values())
        .filter(figure -> !isValid(figure, figures))
        .toList();
  }

  private static boolean isValid(PlayerFigure figure, PlayerFigures figures) {
    return switch (figure) {
      case QUALITY_STEP -> figures.qualityStep().stream().allMatch(PlayerFiguresCheck::isValid);
      case OBSERVED_BITRATE -> isCountWhenKnown(figures.observedBitrate());
      case BUFFER_SECONDS -> isCountWhenKnown(figures.bufferSeconds());
      case DROPPED_FRAMES -> isCountWhenKnown(figures.droppedFrames());
      case STALLS -> isCountWhenKnown(figures.stalls());
      case RESOLUTION ->
          figures.resolution().stream().allMatch(size -> size.width() > 0 && size.height() > 0);
      case VIDEO_CODEC -> figures.videoCodec().stream().allMatch(PlayerFiguresCheck::isText);
      case AUDIO -> figures.audio().stream().allMatch(PlayerFiguresCheck::isValid);
      case DISPLAY -> figures.display().stream().allMatch(PlayerFiguresCheck::isValid);
      case AUDIO_OUTPUT -> figures.audioOutput().stream().allMatch(PlayerFiguresCheck::isValid);
      case SCREEN -> figures.screen().stream().allMatch(PlayerFiguresCheck::isValid);
      case BROWSER -> figures.browser().stream().allMatch(PlayerFiguresCheck::isValid);
    };
  }

  private static boolean isValid(QualityStep step) {
    return step.number() >= 1
        && step.number() <= step.count()
        && isPositiveWhenKnown(step.height())
        && step.bitrate() > 0;
  }

  private static boolean isValid(PlayerAudio audio) {
    return isText(audio.codec())
        && isPositiveWhenKnown(audio.channels())
        && audio.channelLayout().stream().allMatch(layout -> isValid(layout, audio.channels()));
  }

  // The three counts add up to the audio's channel count when the player knew that too.
  private static boolean isValid(PlayerChannelLayout layout, OptionalInt channels) {
    var counts =
        IntStream.of(layout.floorChannels(), layout.lowFrequencyChannels(), layout.heightChannels())
            .asLongStream()
            .toArray();
    var sum = Arrays.stream(counts).sum();
    return Arrays.stream(counts).allMatch(count -> count >= 0)
        && sum > 0
        && channels.stream().allMatch(count -> count == sum);
  }

  private static boolean isValid(PlayerDisplay display) {
    return display.width().isPresent() == display.height().isPresent()
        && isPositiveWhenKnown(display.width())
        && isPositiveWhenKnown(display.height())
        && display.refreshRate().stream().allMatch(PlayerFiguresCheck::isPositive);
  }

  private static boolean isValid(PlayerAudioOutput output) {
    return isText(output.route()) && isPositiveWhenKnown(output.channels());
  }

  private static boolean isValid(PlayerScreen screen) {
    return screen.width() > 0 && screen.height() > 0 && isPositive(screen.pixelRatio());
  }

  private static boolean isValid(PlayerBrowser browser) {
    return isText(browser.name()) && isText(browser.version());
  }

  private static boolean isText(String text) {
    return !text.isBlank()
        && text.codePointCount(0, text.length()) <= MAXIMUM_TEXT_LENGTH
        && text.codePoints().noneMatch(Character::isISOControl);
  }

  private static boolean isCountWhenKnown(OptionalInt value) {
    return value.stream().allMatch(number -> number >= 0);
  }

  private static boolean isCountWhenKnown(OptionalDouble value) {
    return value.stream().allMatch(number -> Double.isFinite(number) && number >= 0);
  }

  private static boolean isPositiveWhenKnown(OptionalInt value) {
    return value.stream().allMatch(number -> number > 0);
  }

  private static boolean isPositive(double value) {
    return Double.isFinite(value) && value > 0;
  }
}
