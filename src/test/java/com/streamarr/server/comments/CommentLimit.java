package com.streamarr.server.comments;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

final class CommentLimit {

  static final int MAX_TEXT_LINES = 3;

  private static final Pattern LICENSE_NOTICE = Pattern.compile("\\b(?:Copyright|License|SPDX)\\b");

  private CommentLimit() {}

  static List<LongComment> longCommentsIn(String source) {
    return blocksOf(new Scanner(source).comments()).stream()
        .filter(block -> block.textLines() > MAX_TEXT_LINES && !block.licenseNotice())
        .map(block -> new LongComment(block.first().line(), block.textLines()))
        .toList();
  }

  private static List<Block> blocksOf(List<Comment> comments) {
    var blocks = new ArrayList<Block>();
    for (var comment : comments) {
      if (!blocks.isEmpty() && blocks.getLast().continuesWith(comment)) {
        blocks.add(blocks.removeLast().join(comment));
        continue;
      }

      blocks.add(Block.of(comment));
    }

    return blocks;
  }

  record LongComment(int line, int textLines) {}

  private record Comment(
      int line,
      int textLines,
      boolean standaloneLineComment,
      boolean opensTheSource,
      boolean namesALicense) {}

  private record Block(Comment first, Comment last, int textLines, boolean namesALicense) {

    static Block of(Comment comment) {
      return new Block(comment, comment, comment.textLines(), comment.namesALicense());
    }

    boolean licenseNotice() {
      return first.opensTheSource() && namesALicense;
    }

    boolean continuesWith(Comment comment) {
      return last.standaloneLineComment()
          && comment.standaloneLineComment()
          && comment.line() == last.line() + 1;
    }

    Block join(Comment comment) {
      return new Block(
          first,
          comment,
          textLines + comment.textLines(),
          namesALicense || comment.namesALicense());
    }
  }

  private static final class Scanner {

    private static final String TEXT_BLOCK_QUOTES = "\"\"\"";

    private final String source;
    private final List<Comment> comments = new ArrayList<>();
    private int index;
    private int line = 1;
    private int lineCountedTo;

    Scanner(String source) {
      this.source = source;
    }

    List<Comment> comments() {
      while (index < source.length()) {
        scanToken();
      }

      return comments;
    }

    private void scanToken() {
      if (source.startsWith("//", index)) {
        lineComment();
        return;
      }

      if (source.startsWith("/*", index)) {
        blockComment();
        return;
      }

      if (source.startsWith(TEXT_BLOCK_QUOTES, index)) {
        skipLiteral(TEXT_BLOCK_QUOTES);
        return;
      }

      var character = source.charAt(index);
      if (character == '"' || character == '\'') {
        skipLiteral(String.valueOf(character));
        return;
      }

      index++;
    }

    private void skipLiteral(String quotes) {
      index += quotes.length();
      var endsAtLineBreak = quotes.length() == 1;
      while (index < source.length()) {
        if (source.startsWith(quotes, index)) {
          index += quotes.length();
          return;
        }

        if (endsAtLineBreak && source.charAt(index) == '\n') {
          return;
        }

        index += source.charAt(index) == '\\' ? 2 : 1;
      }
    }

    private void lineComment() {
      var end = source.indexOf('\n', index);
      if (end < 0) {
        end = source.length();
      }

      var text = source.substring(index + 2, end);
      addComment(lineCommentHoldsText(text) ? 1 : 0, standsAlone(index), text);
      index = end;
    }

    private static boolean lineCommentHoldsText(String text) {
      var trimmed = text.stripTrailing();
      return !trimmed.isEmpty() && !trimmed.equals("/");
    }

    private void blockComment() {
      var close = source.indexOf("*/", index + 2);
      var end = close < 0 ? source.length() : close + 2;
      var text = source.substring(index + 2, close < 0 ? source.length() : close);
      var textLines = (int) text.lines().map(String::strip).filter(Scanner::holdsText).count();
      addComment(textLines, false, text);
      index = end;
    }

    private static boolean holdsText(String strippedLine) {
      return !strippedLine.isEmpty() && !strippedLine.equals("*");
    }

    private boolean standsAlone(int commentStart) {
      var lineStart = source.lastIndexOf('\n', commentStart - 1) + 1;
      return source.substring(lineStart, commentStart).isBlank();
    }

    private void addComment(int textLines, boolean standaloneLineComment, String text) {
      comments.add(
          new Comment(
              lineAt(index),
              textLines,
              standaloneLineComment,
              comments.isEmpty() && source.substring(0, index).isBlank(),
              LICENSE_NOTICE.matcher(text).find()));
    }

    private int lineAt(int offset) {
      for (; lineCountedTo < offset; lineCountedTo++) {
        if (source.charAt(lineCountedTo) == '\n') {
          line++;
        }
      }

      return line;
    }
  }
}
