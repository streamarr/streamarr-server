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
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Source Comment Limit Tests")
class SourceCommentLimitTest {

  private static final Path MAIN_SOURCES = Path.of("src/main/java");
  private static final Path TEST_SOURCES = Path.of("src/test/java");
  private static final Path GENERATED_SOURCES =
      MAIN_SOURCES.resolve("com/streamarr/server/jooq/generated");

  @Test
  @DisplayName("Should hold every comment to three lines of text when scanning the Java sources")
  void shouldHoldEveryCommentToThreeLinesOfTextWhenScanningTheJavaSources() throws IOException {
    var project = Path.of("");
    var sources = checkedJavaSources(project);

    assertThat(sources)
        .anyMatch(source -> source.startsWith(MAIN_SOURCES))
        .anyMatch(source -> source.startsWith(TEST_SOURCES));
    assertThat(longCommentsIn(project, sources))
        .as(
            "comments over %d lines of text: keep what the code cannot say, and move the rest"
                + " into the code, a test, an ADR or an issue",
            CommentLimit.MAX_TEXT_LINES)
        .isEmpty();
  }

  @Test
  @DisplayName("Should report a comment over the limit when a new Java migration holds it")
  void shouldReportACommentOverTheLimitWhenANewJavaMigrationHoldsIt(@TempDir Path project)
      throws IOException {
    var migration = project.resolve(MAIN_SOURCES).resolve("db/migration/V999__Add_Example.java");
    Files.createDirectories(migration.getParent());
    Files.createDirectories(project.resolve(TEST_SOURCES));
    Files.writeString(
        migration,
        """
        // one
        // two
        // three
        // four
        public class V999__Add_Example {}
        """);

    assertThat(longCommentsIn(project, checkedJavaSources(project)))
        .containsExactly(
            "src/main/java/db/migration/V999__Add_Example.java:1 holds 4 lines of text");
  }

  private static List<Path> checkedJavaSources(Path project) throws IOException {
    try (var mainSources = Files.walk(project.resolve(MAIN_SOURCES));
        var testSources = Files.walk(project.resolve(TEST_SOURCES))) {
      return Stream.concat(mainSources, testSources)
          .filter(path -> path.toString().endsWith(".java"))
          .filter(path -> !path.startsWith(project.resolve(GENERATED_SOURCES)))
          .toList();
    }
  }

  private static List<String> longCommentsIn(Path project, List<Path> sources) {
    return sources.stream().flatMap(source -> longCommentsIn(project, source)).toList();
  }

  private static Stream<String> longCommentsIn(Path project, Path source) {
    try {
      return CommentLimit.longCommentsIn(Files.readString(source)).stream()
          .map(
              comment ->
                  "%s:%d holds %d lines of text"
                      .formatted(project.relativize(source), comment.line(), comment.textLines()));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
