package com.streamarr.server.domain.streaming;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.NonNull;

/**
 * One text subtitle track's WebVTT document as a subtitle extraction stores it, with cue times in
 * media time (ADR 0112). A subtitle rendition cuts it into one WebVTT segment per media segment of
 * its stream session.
 */
public final class WebVttDocument {

  private static final String SIGNATURE = "WEBVTT";
  private static final String TIMING_ARROW = "-->";
  private static final Pattern TIMING_LINE = Pattern.compile("^(\\S+)[ \\t]+-->[ \\t]+(\\S+)");
  private static final Pattern TIMESTAMP =
      Pattern.compile("(?:(\\d{2,12}):)?([0-5]\\d):([0-5]\\d)\\.(\\d{3})");
  private static final Pattern HEADER_BLOCK_START = Pattern.compile("(?:REGION|STYLE)[ \\t]*");
  private static final char BYTE_ORDER_MARK = '\uFEFF';
  private static final String SEGMENT_HEADER =
      SIGNATURE + "\nX-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000\n";

  private final List<HeaderBlock> headerBlocks;
  private final List<Cue> cues;

  private WebVttDocument(List<HeaderBlock> headerBlocks, List<Cue> cues) {
    this.headerBlocks = headerBlocks;
    this.cues = cues;
  }

  /**
   * Reads a WebVTT document's region and style blocks before its first cue, and its cues; a note,
   * or a block without a timing line of two WebVTT timestamps, is left out.
   *
   * @throws NotAWebVttDocumentException when the text lacks the {@code WEBVTT} signature
   */
  public static WebVttDocument parse(@NonNull String text) {
    var body = stripByteOrderMark(normalizeLineEndings(text));
    requireWebVttSignature(body);
    var lines = body.split("\n", -1);
    var blocks = collectBlocks(lines, firstBlockIndex(lines));

    return fromBlocks(blocks);
  }

  /**
   * The WebVTT segment of one media segment's interval: the signature, the identity timestamp map,
   * the region and style blocks, and every overlapping cue unchanged and in document order, so a
   * cue that spans a boundary repeats in both segments with its own times.
   */
  public String segment(@NonNull MediaTimeRange interval) {
    var segment = new StringBuilder();
    segment.append(SEGMENT_HEADER);

    for (var headerBlock : headerBlocks) {
      appendBlock(segment, headerBlock.lines());
    }

    for (var cue : cues) {
      if (overlaps(cue, interval)) {
        appendBlock(segment, cue.lines());
      }
    }

    return segment.toString();
  }

  private static String normalizeLineEndings(String text) {
    return text.replace("\r\n", "\n").replace("\r", "\n");
  }

  private static String stripByteOrderMark(String text) {
    if (!text.isEmpty() && text.charAt(0) == BYTE_ORDER_MARK) {
      return text.substring(1);
    }

    return text;
  }

  private static void requireWebVttSignature(String body) {
    var signed =
        body.startsWith(SIGNATURE)
            && (body.length() == SIGNATURE.length()
                || isSignatureTerminator(body.charAt(SIGNATURE.length())));
    if (!signed) {
      throw new NotAWebVttDocumentException("The text does not open with the WebVTT signature");
    }
  }

  private static boolean isSignatureTerminator(char character) {
    return character == ' ' || character == '\t' || character == '\n';
  }

  private static int firstBlockIndex(String[] lines) {
    for (int i = 0; i < lines.length; i++) {
      if (lines[i].isEmpty()) {
        return i + 1;
      }
    }

    return lines.length;
  }

  private static List<List<String>> collectBlocks(String[] lines, int start) {
    var blocks = new ArrayList<List<String>>();
    var current = new ArrayList<String>();

    for (int i = start; i < lines.length; i++) {
      var line = lines[i];
      if (!line.isEmpty()) {
        current.add(line);
        continue;
      }

      if (!current.isEmpty()) {
        blocks.add(List.copyOf(current));
        current = new ArrayList<>();
      }
    }

    if (!current.isEmpty()) {
      blocks.add(List.copyOf(current));
    }

    return blocks;
  }

  private static WebVttDocument fromBlocks(List<List<String>> blocks) {
    var headerBlocks = new ArrayList<HeaderBlock>();
    var cues = new ArrayList<Cue>();
    var seenFirstCue = false;

    for (var block : blocks) {
      var cue = parseCue(block);
      if (cue.isPresent()) {
        cues.add(cue.get());
        seenFirstCue = true;
        continue;
      }

      if (!seenFirstCue && isHeaderBlock(block)) {
        headerBlocks.add(new HeaderBlock(block));
      }
    }

    return new WebVttDocument(List.copyOf(headerBlocks), List.copyOf(cues));
  }

  private static Optional<Cue> parseCue(List<String> block) {
    var timing = timingLine(block).map(TIMING_LINE::matcher).filter(Matcher::lookingAt);
    if (timing.isEmpty()) {
      return Optional.empty();
    }

    var start = parseTimestamp(timing.get().group(1));
    var end = parseTimestamp(timing.get().group(2));
    if (start.isEmpty() || end.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(new Cue(start.get(), end.get(), block));
  }

  // The timing line is a block's first line, or its second after a cue identifier.
  private static Optional<String> timingLine(List<String> block) {
    return block.stream().limit(2).filter(line -> line.contains(TIMING_ARROW)).findFirst();
  }

  private static Optional<Duration> parseTimestamp(String value) {
    var timestamp = TIMESTAMP.matcher(value);
    if (!timestamp.matches()) {
      return Optional.empty();
    }

    var hours = Optional.ofNullable(timestamp.group(1)).map(Long::parseLong).orElse(0L);
    return Optional.of(
        Duration.ofHours(hours)
            .plusMinutes(Long.parseLong(timestamp.group(2)))
            .plusSeconds(Long.parseLong(timestamp.group(3)))
            .plusMillis(Long.parseLong(timestamp.group(4))));
  }

  private static boolean isHeaderBlock(List<String> block) {
    return HEADER_BLOCK_START.matcher(block.getFirst()).matches();
  }

  private static boolean overlaps(Cue cue, MediaTimeRange interval) {
    return cue.start().compareTo(interval.end()) < 0 && cue.end().compareTo(interval.start()) > 0;
  }

  private static void appendBlock(StringBuilder segment, List<String> lines) {
    segment.append('\n');

    for (var line : lines) {
      segment.append(line).append('\n');
    }
  }

  private record HeaderBlock(List<String> lines) {}

  private record Cue(Duration start, Duration end, List<String> lines) {}
}
