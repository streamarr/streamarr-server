package com.streamarr.server.domain.streaming;

import java.io.BufferedReader;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.NonNull;

/**
 * Cuts a text subtitle track's stored WebVTT document, whose cue times are media time (ADR 0112),
 * into WebVTT segments: the signature, an identity timestamp map, the region and style blocks, and
 * every cue that overlaps the segment's interval, unchanged and in document order.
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

  private WebVttDocument() {}

  /**
   * The WebVTT segment of the interval. A WebVTT document lists its cues in order of start time, so
   * reading stops at the first cue that starts at or after the interval's end.
   *
   * @throws NotAWebVttDocumentException when the document lacks the {@code WEBVTT} signature
   */
  public static String segment(@NonNull BufferedReader document, @NonNull MediaTimeRange interval)
      throws IOException {
    requireWebVttSignature(document.readLine());
    skipHeader(document);
    var segment = new StringBuilder(SEGMENT_HEADER);
    var firstCue = appendHeaderBlocks(document, segment);
    appendOverlappingCues(document, firstCue, interval, segment);
    return segment.toString();
  }

  private static void requireWebVttSignature(String firstLine) {
    var line = stripByteOrderMark(Optional.ofNullable(firstLine).orElse(""));
    var signed =
        line.startsWith(SIGNATURE)
            && (line.length() == SIGNATURE.length()
                || isSignatureTerminator(line.charAt(SIGNATURE.length())));
    if (!signed) {
      throw new NotAWebVttDocumentException("The text does not open with the WebVTT signature");
    }
  }

  private static String stripByteOrderMark(String line) {
    if (!line.isEmpty() && line.charAt(0) == BYTE_ORDER_MARK) {
      return line.substring(1);
    }

    return line;
  }

  private static boolean isSignatureTerminator(char character) {
    return character == ' ' || character == '\t';
  }

  // The header runs from the signature to the first blank line; a segment repeats none of it.
  private static void skipHeader(BufferedReader document) throws IOException {
    var line = document.readLine();
    while (line != null && !line.isEmpty()) {
      line = document.readLine();
    }
  }

  // Appends the region and style blocks before the first cue, and returns the first cue's head.
  private static Optional<BlockHead> appendHeaderBlocks(
      BufferedReader document, StringBuilder segment) throws IOException {
    var head = nextBlockHead(document);
    for (; head.isPresent() && head.get().cue().isEmpty(); head = nextBlockHead(document)) {
      if (head.get().isHeaderBlock()) {
        appendBlock(document, head.get(), segment);
        continue;
      }

      skipRestOfBlock(document, head.get());
    }

    return head;
  }

  private static void appendOverlappingCues(
      BufferedReader document,
      Optional<BlockHead> firstCue,
      MediaTimeRange interval,
      StringBuilder segment)
      throws IOException {
    for (var head = firstCue; head.isPresent(); head = nextBlockHead(document)) {
      var cue = head.get().cue();
      if (cue.isPresent() && cue.get().start().compareTo(interval.end()) >= 0) {
        return;
      }

      if (cue.filter(found -> overlaps(found, interval)).isPresent()) {
        appendBlock(document, head.get(), segment);
        continue;
      }

      skipRestOfBlock(document, head.get());
    }
  }

  // The first lines of the next block, after any blank lines: enough to find its timing line.
  private static Optional<BlockHead> nextBlockHead(BufferedReader document) throws IOException {
    var first = document.readLine();
    while (first != null && first.isEmpty()) {
      first = document.readLine();
    }

    if (first == null) {
      return Optional.empty();
    }

    if (first.contains(TIMING_ARROW)) {
      return Optional.of(new BlockHead(List.of(first), false));
    }

    var second = document.readLine();
    if (second == null || second.isEmpty()) {
      return Optional.of(new BlockHead(List.of(first), true));
    }

    return Optional.of(new BlockHead(List.of(first, second), false));
  }

  private static void appendBlock(BufferedReader document, BlockHead head, StringBuilder segment)
      throws IOException {
    segment.append('\n');
    head.lines().forEach(line -> segment.append(line).append('\n'));
    if (head.ended()) {
      return;
    }

    var line = document.readLine();
    while (line != null && !line.isEmpty()) {
      segment.append(line).append('\n');
      line = document.readLine();
    }
  }

  // Reads to the blank line that ends the block one character at a time, so it keeps no line.
  private static void skipRestOfBlock(BufferedReader document, BlockHead head) throws IOException {
    if (head.ended()) {
      return;
    }

    var atLineStart = true;
    for (var character = document.read(); character != -1; character = document.read()) {
      if (character != '\n' && character != '\r') {
        atLineStart = false;
        continue;
      }

      skipLineFeedAfterCarriageReturn(document, character);
      if (atLineStart) {
        return;
      }

      atLineStart = true;
    }
  }

  private static void skipLineFeedAfterCarriageReturn(BufferedReader document, int character)
      throws IOException {
    if (character != '\r') {
      return;
    }

    document.mark(1);
    if (document.read() != '\n') {
      document.reset();
    }
  }

  private static boolean overlaps(Cue cue, MediaTimeRange interval) {
    return cue.start().compareTo(interval.end()) < 0 && cue.end().compareTo(interval.start()) > 0;
  }

  // A block's first line, and its second when the first holds no timing; ended when that is all.
  private record BlockHead(List<String> lines, boolean ended) {

    // The timing line is a block's first line, or its second after a cue identifier.
    Optional<Cue> cue() {
      var timing =
          lines.stream()
              .filter(line -> line.contains(TIMING_ARROW))
              .findFirst()
              .map(TIMING_LINE::matcher)
              .filter(Matcher::lookingAt);
      if (timing.isEmpty()) {
        return Optional.empty();
      }

      var start = parseTimestamp(timing.get().group(1));
      var end = parseTimestamp(timing.get().group(2));
      if (start.isEmpty() || end.isEmpty()) {
        return Optional.empty();
      }

      return Optional.of(new Cue(start.get(), end.get()));
    }

    boolean isHeaderBlock() {
      return HEADER_BLOCK_START.matcher(lines.getFirst()).matches();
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
  }

  private record Cue(Duration start, Duration end) {}
}
