package com.streamarr.server.comments;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.comments.CommentLimit.Syntax;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Source Comment Limit Tests")
class SourceCommentLimitTest {

  private static final Path MAIN_SOURCES = Path.of("src/main/java");
  private static final Path TEST_SOURCES = Path.of("src/test/java");
  private static final Path GENERATED_SOURCES =
      MAIN_SOURCES.resolve("com/streamarr/server/jooq/generated");
  private static final Path SQL_MIGRATIONS = Path.of("src/main/resources/db/migration");
  // Main held migrations up to V135 when this check began. Applied migrations never change, so
  // only a newer one, or one without a version, is checked.
  private static final long[] NEWEST_APPLIED_MIGRATION = {135};
  private static final Pattern MIGRATION_VERSION = Pattern.compile("V(\\d+(?:[._]\\d+)*)__.*");

  private static final String LONG_SQL_COMMENT =
      """
      -- one
      -- two
      -- three
      -- four
      CREATE TABLE example (id INT);
      """;
  private static final String LONG_YAML_COMMENT =
      """
      # one
      # two
      # three
      # four
      key: value
      """;

  @Test
  @DisplayName("Should hold every comment to three lines of text when scanning the sources")
  void shouldHoldEveryCommentToThreeLinesOfTextWhenScanningTheSources() throws IOException {
    var project = Path.of("");
    var sources = checkedSources(project);

    assertThat(sources)
        .anyMatch(source -> source.startsWith(MAIN_SOURCES))
        .anyMatch(source -> source.startsWith(TEST_SOURCES))
        .contains(Path.of("src/main/resources/application.yml"), Path.of("docker-compose.yml"));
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
    var migration =
        write(
            project,
            MAIN_SOURCES.resolve("db/migration/V999__Add_Example.java"),
            """
            // one
            // two
            // three
            // four
            public class V999__Add_Example {}
            """);

    assertThat(longCommentsIn(project, checkedSources(project)))
        .containsExactly(migration + ":1 holds 4 lines of text");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {"V136__Add_Example.sql", "V135_1__Add_Example.sql", "R__Refresh_Example.sql"})
  @DisplayName("Should report a comment over the limit when a new SQL migration holds it")
  void shouldReportACommentOverTheLimitWhenANewSqlMigrationHoldsIt(
      String fileName, @TempDir Path project) throws IOException {
    var migration = write(project, SQL_MIGRATIONS.resolve(fileName), LONG_SQL_COMMENT);

    assertThat(longCommentsIn(project, checkedSources(project)))
        .containsExactly(migration + ":1 holds 4 lines of text");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"V135__Applied_Example.sql", "V024__Applied_Example.sql"})
  @DisplayName("Should skip a comment over the limit when an applied SQL migration holds it")
  void shouldSkipACommentOverTheLimitWhenAnAppliedSqlMigrationHoldsIt(
      String fileName, @TempDir Path project) throws IOException {
    write(project, SQL_MIGRATIONS.resolve(fileName), LONG_SQL_COMMENT);

    assertThat(longCommentsIn(project, checkedSources(project))).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "docker-compose.yml",
        ".github/workflows/ci.yml",
        "deploy/kubernetes/example.yaml",
        "src/test/resources/application-test.yml"
      })
  @DisplayName("Should report a comment over the limit when a YAML file holds it")
  void shouldReportACommentOverTheLimitWhenAYamlFileHoldsIt(String path, @TempDir Path project)
      throws IOException {
    var yaml = write(project, Path.of(path), LONG_YAML_COMMENT);

    assertThat(longCommentsIn(project, checkedSources(project)))
        .containsExactly(yaml + ":1 holds 4 lines of text");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"target/classes/application.yml", ".idea/example.yml"})
  @DisplayName("Should skip a YAML file when it sits under target or a hidden directory")
  void shouldSkipAYamlFileWhenItSitsUnderTargetOrAHiddenDirectory(
      String path, @TempDir Path project) throws IOException {
    write(project, Path.of(path), LONG_YAML_COMMENT);

    assertThat(longCommentsIn(project, checkedSources(project))).isEmpty();
  }

  private static Path write(Path project, Path path, String content) throws IOException {
    for (var directory : List.of(MAIN_SOURCES, TEST_SOURCES, SQL_MIGRATIONS)) {
      Files.createDirectories(project.resolve(directory));
    }

    Files.createDirectories(project.resolve(path).getParent());
    Files.writeString(project.resolve(path), content);
    return path;
  }

  private static List<Path> checkedSources(Path project) throws IOException {
    return Stream.of(javaSources(project), yamlFiles(project), newSqlMigrations(project))
        .flatMap(List::stream)
        .map(project::relativize)
        .toList();
  }

  private static List<Path> javaSources(Path project) throws IOException {
    try (var mainSources = Files.walk(project.resolve(MAIN_SOURCES));
        var testSources = Files.walk(project.resolve(TEST_SOURCES))) {
      return Stream.concat(mainSources, testSources)
          .filter(path -> path.toString().endsWith(".java"))
          .filter(path -> !path.startsWith(project.resolve(GENERATED_SOURCES)))
          .toList();
    }
  }

  private static List<Path> yamlFiles(Path project) throws IOException {
    var files = new ArrayList<Path>();
    Files.walkFileTree(
        project,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
            return directory.equals(project) || !isBuildOrToolDirectory(directory)
                ? FileVisitResult.CONTINUE
                : FileVisitResult.SKIP_SUBTREE;
          }

          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            var name = file.getFileName().toString();
            if (name.endsWith(".yml") || name.endsWith(".yaml")) {
              files.add(file);
            }

            return FileVisitResult.CONTINUE;
          }
        });
    return files;
  }

  private static boolean isBuildOrToolDirectory(Path directory) {
    var name = directory.getFileName().toString();
    return name.equals("target") || (name.startsWith(".") && !name.equals(".github"));
  }

  private static List<Path> newSqlMigrations(Path project) throws IOException {
    try (var migrations = Files.walk(project.resolve(SQL_MIGRATIONS))) {
      return migrations
          .filter(path -> path.toString().endsWith(".sql"))
          .filter(SourceCommentLimitTest::isNewerThanTheAppliedMigrations)
          .toList();
    }
  }

  private static boolean isNewerThanTheAppliedMigrations(Path migration) {
    var version = MIGRATION_VERSION.matcher(migration.getFileName().toString());
    if (!version.matches()) {
      return true;
    }

    var parts = Arrays.stream(version.group(1).split("[._]")).mapToLong(Long::parseLong);
    return Arrays.compare(parts.toArray(), NEWEST_APPLIED_MIGRATION) > 0;
  }

  private static Syntax syntaxOf(Path source) {
    var name = source.getFileName().toString();
    return switch (name.substring(name.lastIndexOf('.') + 1)) {
      case "java" -> Syntax.JAVA;
      case "sql" -> Syntax.SQL;
      default -> Syntax.YAML;
    };
  }

  private static List<String> longCommentsIn(Path project, List<Path> sources) {
    return sources.stream().flatMap(source -> longCommentsIn(project, source)).toList();
  }

  private static Stream<String> longCommentsIn(Path project, Path source) {
    try {
      return CommentLimit.longCommentsIn(
              Files.readString(project.resolve(source)), syntaxOf(source))
          .stream()
          .map(
              comment ->
                  "%s:%d holds %d lines of text"
                      .formatted(source, comment.line(), comment.textLines()));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
