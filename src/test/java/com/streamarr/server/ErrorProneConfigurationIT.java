package com.streamarr.server;

import static com.streamarr.server.support.ProcessTestSupport.awaitCompletion;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("IntegrationTest")
@DisplayName("Error Prone Configuration Integration Tests")
class ErrorProneConfigurationIT {

  @TempDir private Path project;

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "src/main/java, compiler:compile@default-compile",
    "src/test/java, compiler:testCompile@default-testCompile"
  })
  @DisplayName("Should refuse to compile when an argument has a type that can never match")
  void shouldRefuseToCompileWhenAnArgumentHasATypeThatCanNeverMatch(
      String sourceDirectory, String goal) throws Exception {
    Files.copy(Path.of("pom.xml"), project.resolve("pom.xml"));
    FileUtils.copyDirectory(new File(".mvn"), project.resolve(".mvn").toFile());
    var sources = Files.createDirectories(project.resolve(sourceDirectory));
    Files.writeString(
        sources.resolve("WrongTypes.java"),
        """
        import java.util.Map;
        import java.util.UUID;

        class WrongTypes {
          String lookup(Map<UUID, String> names, String id) {
            return names.get(id);
          }

          boolean comparison(UUID id, String text) {
            return id.equals(text);
          }

          void violationOfACheckThatIsOff() {
            new IllegalStateException();
          }
        }
        """);

    var build = runMaven(goal);

    assertThat(build.exitCode()).as(build.output()).isNotZero();
    assertThat(build.output())
        .contains("[CollectionIncompatibleType]", "[EqualsIncompatibleType]")
        .doesNotContain("[DeadException]");
  }

  private Build runMaven(String goal) throws Exception {
    var log = project.resolve("build.log");
    var builder =
        new ProcessBuilder(
                Path.of(failsafeProperty("streamarr.test.maven.home"), "bin", "mvn").toString(),
                "--batch-mode",
                "--quiet",
                "--offline",
                "-Dmaven.repo.local=" + failsafeProperty("localRepository"),
                // Otherwise Maven refuses files from a mirror that only the outer build knows.
                "-Daether.enhancedLocalRepository.trackingFilename=none",
                goal)
            .directory(project.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
    builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
    // Meant for the outer Maven: a relative path or a debug port in them fails in a second one.
    builder
        .environment()
        .keySet()
        .removeAll(List.of("MAVEN_ARGS", "MAVEN_OPTS", "MAVEN_DEBUG_OPTS"));
    var process = builder.start();
    awaitCompletion(process, Duration.ofMinutes(2), "Maven finished");
    return new Build(process.exitValue(), Files.readString(log));
  }

  private static String failsafeProperty(String name) {
    var value = System.getProperty(name);
    assertThat(value).as("system property %s, which Failsafe sets", name).isNotNull();
    return value;
  }

  private record Build(int exitCode, String output) {}
}
