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
  // A block whose first or second line runs past this is left out, so reading keeps no long line.
  private static final int HEAD_LINE_LIMIT = 4_096;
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
    var signatureEnd = readWebVttSignature(document);
    // The header runs from the signature to the first blank line; a segment repeats none of it.
    skipRestOfBlock(document, signatureEnd);
    var segment = new StringBuilder(SEGMENT_HEADER);
    var firstCue = appendHeaderBlocks(document, segment);
    appendOverlappingCues(document, firstCue, interval, segment);
    return segment.toString();
  }

  private static HeadEnd readWebVttSignature(BufferedReader document) throws IOException {
    return readHeadLine(document)
        .filter(WebVttDocument::isSignatureLine)
        .map(HeadLine::end)
        .orElseThrow(
            () ->
                new NotAWebVttDocumentException(
                    "The text does not open with the WebVTT signature"));
  }

  private static boolean isSignatureLine(HeadLine firstLine) {
    var line = stripByteOrderMark(firstLine.text());
    return line.startsWith(SIGNATURE)
        && (line.length() == SIGNATURE.length()
            || isSignatureTerminator(line.charAt(SIGNATURE.length())));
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

  // Appends the region and style blocks before the first cue, and returns the first cue's head.
  private static Optional<BlockHead> appendHeaderBlocks(
      BufferedReader document, StringBuilder segment) throws IOException {
    var head = nextBlockHead(document);
    for (; head.isPresent() && head.get().cue().isEmpty(); head = nextBlockHead(document)) {
      if (head.get().isHeaderBlock()) {
        appendBlock(document, head.get(), segment);
        continue;
      }

      skipRestOfBlock(document, head.get().end());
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

      skipRestOfBlock(document, head.get().end());
    }
  }

  // The first lines of the next block, after any blank lines: enough to find its timing line.
  private static Optional<BlockHead> nextBlockHead(BufferedReader document) throws IOException {
    var first = readHeadLine(document);
    while (first.filter(HeadLine::isBlank).isPresent()) {
      first = readHeadLine(document);
    }

    if (first.isEmpty()) {
      return Optional.empty();
    }

    if (first.get().cut() || first.get().text().contains(TIMING_ARROW)) {
      return Optional.of(new BlockHead(List.of(first.get().text()), first.get().end()));
    }

    var second = readHeadLine(document).filter(line -> !line.isBlank());
    if (second.isEmpty()) {
      return Optional.of(new BlockHead(List.of(first.get().text()), HeadEnd.AT_BLOCK_END));
    }

    var lines = List.of(first.get().text(), second.get().text());
    return Optional.of(new BlockHead(lines, second.get().end()));
  }

  // A line of at most HEAD_LINE_LIMIT characters; reading stops inside a longer one, cut there.
  private static Optional<HeadLine> readHeadLine(BufferedReader document) throws IOException {
    var line = new StringBuilder();
    for (var character = document.read(); character != -1; character = document.read()) {
      if (character == '\n' || character == '\r') {
        skipLineFeedAfterCarriageReturn(document, character);
        return Optional.of(new HeadLine(line.toString(), false));
      }

      if (line.length() == HEAD_LINE_LIMIT) {
        return Optional.of(new HeadLine(line.toString(), true));
      }

      line.append((char) character);
    }

    return Optional.of(line.toString())
        .filter(text -> !text.isEmpty())
        .map(text -> new HeadLine(text, false));
  }

  private static void appendBlock(BufferedReader document, BlockHead head, StringBuilder segment)
      throws IOException {
    segment.append('\n');
    head.lines().forEach(line -> segment.append(line).append('\n'));
    if (head.end() == HeadEnd.AT_BLOCK_END) {
      return;
    }

    var line = document.readLine();
    while (line != null && !line.isEmpty()) {
      segment.append(line).append('\n');
      line = document.readLine();
    }
  }

  // Reads to the blank line that ends the block one character at a time, so it keeps no line.
  private static void skipRestOfBlock(BufferedReader document, HeadEnd end) throws IOException {
    if (end == HeadEnd.AT_BLOCK_END) {
      return;
    }

    var atLineStart = end == HeadEnd.AT_LINE_START;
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

  // Where reading stopped: at a line's start, at the blank line that ends the block, or in a line.
  private enum HeadEnd {
    AT_LINE_START,
    AT_BLOCK_END,
    INSIDE_LONG_LINE
  }

  private record HeadLine(String text, boolean cut) {

    boolean isBlank() {
      return text.isEmpty();
    }

    HeadEnd end() {
      return cut ? HeadEnd.INSIDE_LONG_LINE : HeadEnd.AT_LINE_START;
    }
  }

  // A block's first line, its second when the first holds no timing, and where reading stopped.
  private record BlockHead(List<String> lines, HeadEnd end) {

    Optional<Cue> cue() {
      var timing = timingLine().map(TIMING_LINE::matcher).filter(Matcher::lookingAt);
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
      return end != HeadEnd.INSIDE_LONG_LINE
          && HEADER_BLOCK_START.matcher(lines.getFirst()).matches();
    }

    // The timing line is a block's first line, or its second after a cue identifier; a block whose
    // head is cut in a long line has none.
    private Optional<String> timingLine() {
      if (end == HeadEnd.INSIDE_LONG_LINE) {
        return Optional.empty();
      }

      return lines.stream().filter(line -> line.contains(TIMING_ARROW)).findFirst();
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
