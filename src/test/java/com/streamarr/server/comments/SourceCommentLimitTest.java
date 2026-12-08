package com.streamarr.server.comments;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Source Comment Limit Tests")
class SourceCommentLimitTest {

  private static final Path MAIN_SOURCES = Path.of("src/main/java");
  private static final Path TEST_SOURCES = Path.of("src/test/java");
  private static final List<Path> EXEMPT_SOURCES =
      List.of(
          MAIN_SOURCES.resolve("com/streamarr/server/jooq/generated"),
          MAIN_SOURCES.resolve("db/migration"));

  @Test
  @DisplayName("Should hold every comment to three lines of text when scanning the Java sources")
  void shouldHoldEveryCommentToThreeLinesOfTextWhenScanningTheJavaSources() throws IOException {
    var sources = checkedJavaSources();

    assertThat(sources)
        .anyMatch(source -> source.startsWith(MAIN_SOURCES))
        .anyMatch(source -> source.startsWith(TEST_SOURCES));
    assertThat(sources.stream().flatMap(SourceCommentLimitTest::longCommentsIn))
        .as(
            "comments over %d lines of text: keep what the code cannot say, and move the rest"
                + " into the code, a test, an ADR or an issue",
            CommentLimit.MAX_TEXT_LINES)
        .isEmpty();
  }

  private static List<Path> checkedJavaSources() throws IOException {
    try (var mainSources = Files.walk(MAIN_SOURCES);
        var testSources = Files.walk(TEST_SOURCES)) {
      return Stream.concat(mainSources, testSources)
          .filter(path -> path.toString().endsWith(".java"))
          .filter(path -> EXEMPT_SOURCES.stream().noneMatch(path::startsWith))
          .toList();
    }
  }

  private static Stream<String> longCommentsIn(Path source) {
    try {
      return CommentLimit.longCommentsIn(Files.readString(source)).stream()
          .map(
              comment ->
                  "%s:%d holds %d lines of text"
                      .formatted(source, comment.line(), comment.textLines()));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
