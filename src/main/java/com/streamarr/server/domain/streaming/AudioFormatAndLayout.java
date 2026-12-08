package com.streamarr.server.domain.streaming;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * The source format and channel layout that tell apart audio renditions whose names would otherwise
 * be equal, such as "TrueHD Atmos 7.1" (ADR 0043).
 */
final class AudioFormatAndLayout {

  private static final Pattern TRAILING_BRACKETED_PART = Pattern.compile("\\([^()]*\\)$");

  private AudioFormatAndLayout() {}

  /** The format and the layout joined by a space, without whichever is unknown. */
  static Optional<String> of(@NonNull AudioRenditionTrack rendition) {
    var parts =
        Stream.of(format(rendition), layout(rendition.stream())).flatMap(Optional::stream).toList();
    if (parts.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(String.join(" ", parts));
  }

  private static Optional<String> format(AudioRenditionTrack rendition) {
    var stream = rendition.stream();
    var format =
        stream
            .codec()
            .map(String::strip)
            .filter(codec -> !codec.isEmpty())
            .map(codec -> codecFormat(codec.toLowerCase(Locale.ROOT), stream));
    if (!rendition.copied()) {
      return format;
    }

    return format.map(name -> name + objects(stream));
  }

  private static String codecFormat(String codec, StreamInfo stream) {
    return switch (codec) {
      case "aac" -> "AAC";
      case "ac3" -> "AC-3";
      case "eac3" -> "E-AC-3";
      case "truehd" -> "TrueHD";
      case "dts" -> dtsFormat(stream);
      case "flac" -> "FLAC";
      case "alac" -> "ALAC";
      case "opus" -> "Opus";
      case "mp3" -> "MP3";
      default -> otherFormat(codec);
    };
  }

  private static String dtsFormat(StreamInfo stream) {
    if (stream.audioProfile().filter(profile -> profile.startsWith("DTS-HD MA")).isPresent()) {
      return "DTS-HD MA";
    }

    return "DTS";
  }

  private static String otherFormat(String codec) {
    if (codec.startsWith("pcm_")) {
      return "PCM";
    }

    return codec.toUpperCase(Locale.ROOT);
  }

  // A copy keeps the track's Dolby Atmos or DTS:X objects, and an encode loses them.
  private static String objects(StreamInfo stream) {
    var profile = stream.audioProfile().orElse("");
    var objects = "";
    if (AudioTrackFormat.carriesDolbyAtmos(stream)) {
      objects += " Atmos";
    }

    if (profile.contains("DTS:X")) {
      objects += " DTS:X";
    }

    return objects;
  }

  private static Optional<String> layout(StreamInfo stream) {
    return stream
        .audioProperties()
        .flatMap(AudioStreamProperties::channelLayout)
        .map(AudioFormatAndLayout::layoutWord)
        .filter(word -> !word.isEmpty())
        .or(() -> channelCount(stream));
  }

  // "5.1(side)" shows as "5.1", and "stereo" as "Stereo".
  private static String layoutWord(String channelLayout) {
    var word = TRAILING_BRACKETED_PART.matcher(channelLayout.strip()).replaceAll("").strip();
    if (word.isEmpty() || !Character.isLetter(word.charAt(0))) {
      return word;
    }

    return Character.toUpperCase(word.charAt(0)) + word.substring(1);
  }

  private static Optional<String> channelCount(StreamInfo stream) {
    var channels = stream.channels().orElse(0);
    if (channels <= 0) {
      return Optional.empty();
    }

    if (channels == 1) {
      return Optional.of("1 channel");
    }

    return Optional.of(channels + " channels");
  }
}
