package com.streamarr.server.compose;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import lombok.Builder;
import lombok.NonNull;

/**
 * One project of the repository's {@code docker-compose.yml} and an override file, run through the
 * {@code docker compose} command as a ServerAdmin runs it.
 */
final class ComposeProject {

  // Pulling the images and stopping the server within its 15 s grace period fit in this bound.
  private static final Duration COMMAND_BOUND = Duration.ofMinutes(5);

  private final List<String> compose;
  private final Map<String, String> environment;

  @Builder
  private ComposeProject(
      @NonNull String name, @NonNull Path override, @NonNull Map<String, String> environment) {
    compose =
        List.of(
            "docker",
            "compose",
            "--project-name",
            name,
            "--file",
            "docker-compose.yml",
            "--file",
            override.toString(),
            "--env-file",
            "worker-image.env");
    this.environment = Map.copyOf(environment);
  }

  void up() {
    run("up", "--detach");
  }

  void down() {
    run("down", "--volumes", "--remove-orphans");
  }

  void stop(String service) {
    run("stop", service);
  }

  void start(String service) {
    run("start", service);
  }

  void pause(String service) {
    run("pause", service);
  }

  void unpause(String service) {
    run("unpause", service);
  }

  /** Replaces the services' containers with new containers from the same images. */
  void recreate(String... services) {
    var arguments = new ArrayList<>(List.of("up", "--detach", "--force-recreate"));
    arguments.addAll(List.of(services));
    run(arguments.toArray(String[]::new));
  }

  /** The standard output of the command, run in the service's container. */
  String exec(String service, String... command) {
    var arguments = new ArrayList<>(List.of("exec", "--no-TTY", service));
    arguments.addAll(List.of(command));
    return run(arguments.toArray(String[]::new));
  }

  void copyToService(Path source, String service, String target) {
    run("cp", source.toString(), service + ":" + target);
  }

  void copyFromService(String service, String source, Path target) {
    run("cp", service + ":" + source, target.toString());
  }

  /**
   * Writes the logs of the project's containers to the file, including the containers that replace
   * them, until the returned process ends.
   */
  Process followLogs(Path file) {
    try {
      return composeCommand("logs", "--follow", "--no-color", "--timestamps")
          .redirectErrorStream(true)
          .redirectOutput(file.toFile())
          .start();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Writes the logs that the project's containers have written so far to the file. */
  void saveLogs(Path file) {
    try {
      Files.writeString(file, run("logs", "--no-color", "--timestamps"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private ProcessBuilder composeCommand(String... arguments) {
    var command = new ArrayList<>(compose);
    command.addAll(List.of(arguments));
    var builder = new ProcessBuilder(command);
    builder.environment().putAll(environment);
    return builder;
  }

  private String run(String... arguments) {
    var builder = composeCommand(arguments);
    var command = builder.command();
    try {
      var process = builder.start();
      var output = read(process.getInputStream());
      var errors = read(process.getErrorStream());
      var finished = process.waitFor(COMMAND_BOUND.toMillis(), TimeUnit.MILLISECONDS);
      if (!finished) {
        process.destroyForcibly();
      }

      assertThat(finished).as("%s finished within %s", command, COMMAND_BOUND).isTrue();
      assertThat(process.exitValue()).as("%s: %s", command, errors.join()).isZero();
      return output.join();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while running " + command, e);
    }
  }

  private static CompletableFuture<String> read(InputStream stream) {
    return CompletableFuture.supplyAsync(
        () -> {
          try (stream) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
  }
}
