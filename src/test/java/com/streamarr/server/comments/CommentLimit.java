package com.streamarr.server.comments;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

final class CommentLimit {

  static final int MAX_TEXT_LINES = 3;

  private static final Pattern LICENSE_NOTICE = Pattern.compile("\\b(?:Copyright|License|SPDX)\\b");

  private CommentLimit() {}

  enum Syntax {
    JAVA("//", Set.of("//", "///"), BlockComments.FLAT),
    SQL("--", Set.of("--"), BlockComments.NESTED),
    YAML("#", Set.of("#"), BlockComments.NONE);

    private final String lineComment;
    private final Set<String> lineCommentDelimiters;
    private final BlockComments blockComments;

    Syntax(String lineComment, Set<String> lineCommentDelimiters, BlockComments blockComments) {
      this.lineComment = lineComment;
      this.lineCommentDelimiters = lineCommentDelimiters;
      this.blockComments = blockComments;
    }
  }

  private enum BlockComments {
    NONE,
    FLAT,
    NESTED
  }

  static List<LongComment> longCommentsIn(String source) {
    return longCommentsIn(source, Syntax.JAVA);
  }

  static List<LongComment> longCommentsIn(String source, Syntax syntax) {
    return blocksOf(new Scanner(source, syntax).comments()).stream()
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
    private static final Set<String> BLOCK_COMMENT_DELIMITERS = Set.of("*", "/*", "/**", "*/");
    // PostgreSQL's dollar-quote tag characters: any non-ASCII character counts as a letter.
    private static final Pattern DOLLAR_QUOTE_TAG =
        Pattern.compile("\\$(?:[A-Za-z_\\x{80}-\\x{10FFFF}][A-Za-z_0-9\\x{80}-\\x{10FFFF}]*)?\\$");

    private final String source;
    private final Syntax syntax;
    private final List<Comment> comments = new ArrayList<>();
    private int index;
    private int line = 1;
    private int lineCountedTo;
    private final Deque<DollarQuote> dollarQuotes = new ArrayDeque<>();

    Scanner(String source, Syntax syntax) {
      this.source = source;
      this.syntax = syntax;
    }

    List<Comment> comments() {
      while (index < source.length()) {
        scanToken();
      }

      return comments;
    }

    private record DollarQuote(int bodyEnd, int end) {}

    private int limit() {
      return dollarQuotes.isEmpty() ? source.length() : dollarQuotes.peek().bodyEnd();
    }

    private void scanToken() {
      if (!dollarQuotes.isEmpty() && index >= dollarQuotes.peek().bodyEnd()) {
        index = dollarQuotes.pop().end();
        return;
      }

      if (source.startsWith(syntax.lineComment, index)) {
        lineComment();
        return;
      }

      if (syntax.blockComments != BlockComments.NONE && source.startsWith("/*", index)) {
        blockComment();
        return;
      }

      index =
          switch (syntax) {
            case JAVA -> javaLiteralEnd();
            case SQL -> sqlLiteralEnd();
            case YAML -> index + 1;
          };
    }

    private int javaLiteralEnd() {
      if (source.startsWith(TEXT_BLOCK_QUOTES, index)) {
        return javaLiteralEnd(TEXT_BLOCK_QUOTES);
      }

      var character = source.charAt(index);
      if (character == '"' || character == '\'') {
        return javaLiteralEnd(String.valueOf(character));
      }

      return index + 1;
    }

    private int javaLiteralEnd(String quotes) {
      var end = index + quotes.length();
      var endsAtLineBreak = quotes.length() == 1;
      while (end < source.length()) {
        if (source.startsWith(quotes, end)) {
          return end + quotes.length();
        }

        if (endsAtLineBreak && source.charAt(end) == '\n') {
          return end;
        }

        end += source.charAt(end) == '\\' ? 2 : 1;
      }

      return end;
    }

    private int sqlLiteralEnd() {
      var quote = source.charAt(index);
      if (quote == '$') {
        return dollarQuoteBodyStart();
      }

      if (quote != '\'' && quote != '"') {
        return index + 1;
      }

      var escapes = quote == '\'' && opensAnEscapeString();
      var doubledQuote = String.valueOf(quote).repeat(2);
      var limit = limit();
      var end = index + 1;
      while (end < limit) {
        if (source.charAt(end) == quote && !source.startsWith(doubledQuote, end)) {
          return end + 1;
        }

        var pair = source.startsWith(doubledQuote, end) || (escapes && source.charAt(end) == '\\');
        end += pair ? 2 : 1;
      }

      return limit;
    }

    // A dollar-quoted body ends at the first copy of its tag. It is scanned for comments, because a
    // PL/pgSQL function body is dollar-quoted, but no token inside it crosses that end.
    private int dollarQuoteBodyStart() {
      var limit = limit();
      var tag = DOLLAR_QUOTE_TAG.matcher(source).region(index, limit);
      if (!tag.lookingAt() || (index > 0 && isIdentifierPart(source.charAt(index - 1)))) {
        return index + 1;
      }

      var close = source.indexOf(tag.group(), tag.end());
      var closed = close >= 0 && close + tag.group().length() <= limit;
      dollarQuotes.push(
          closed
              ? new DollarQuote(close, close + tag.group().length())
              : new DollarQuote(limit, limit));
      return tag.end();
    }

    private boolean opensAnEscapeString() {
      var prefix = index - 1;
      return prefix >= 0
          && Character.toUpperCase(source.charAt(prefix)) == 'E'
          && (prefix == 0 || !isIdentifierPart(source.charAt(prefix - 1)));
    }

    private static boolean isIdentifierPart(char character) {
      return character >= 0x80
          || Character.isLetterOrDigit(character)
          || character == '_'
          || character == '$';
    }

    private void lineComment() {
      var limit = limit();
      var end = source.indexOf('\n', index);
      if (end < 0 || end > limit) {
        end = limit;
      }

      var text = source.substring(index, end);
      var holdsText = !syntax.lineCommentDelimiters.contains(text.stripTrailing());
      addComment(holdsText ? 1 : 0, standsAlone(index), text);
      index = end;
    }

    private void blockComment() {
      var limit = limit();
      var close =
          syntax.blockComments == BlockComments.NESTED
              ? nestedBlockCommentClose(limit)
              : source.indexOf("*/", index + 2);
      if (close + 2 > limit) {
        close = -1;
      }

      var end = close < 0 ? limit : close + 2;
      var text = source.substring(index, end);
      var textLines = (int) text.lines().map(String::strip).filter(Scanner::holdsText).count();
      addComment(textLines, false, text);
      index = end;
    }

    private int nestedBlockCommentClose(int limit) {
      var depth = 1;
      var at = index + 2;
      while (at < limit && depth > 0) {
        if (source.startsWith("/*", at)) {
          depth++;
          at += 2;
          continue;
        }

        if (source.startsWith("*/", at)) {
          depth--;
          at += 2;
          continue;
        }

        at++;
      }

      return depth == 0 ? at - 2 : -1;
    }

    private static boolean holdsText(String strippedLine) {
      return !strippedLine.isEmpty() && !BLOCK_COMMENT_DELIMITERS.contains(strippedLine);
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
