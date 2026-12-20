package com.streamarr.server.config;

import static com.streamarr.server.support.ProcessTestSupport.awaitCompletion;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Failed Contract Push Tests")
class FailedContractPushTest {

  private static final Map<String, String> GIT_ENVIRONMENT =
      Map.of(
          "GIT_CONFIG_NOSYSTEM", "1",
          "GIT_CONFIG_GLOBAL", "/dev/null",
          "GIT_AUTHOR_NAME", "Contract fixture",
          "GIT_AUTHOR_EMAIL", "fixture@example.test",
          "GIT_COMMITTER_NAME", "Contract fixture",
          "GIT_COMMITTER_EMAIL", "fixture@example.test");

  @TempDir private Path directory;

  private Path remote;
  private Path checkout;
  private String pushedCommit;

  @BeforeEach
  void setUp() throws Exception {
    remote = directory.resolve("remote.git");
    checkout = directory.resolve("checkout");
    git(directory, "init", "--quiet", "--bare", "--initial-branch=main", remote.toString());
    git(directory, "init", "--quiet", "--initial-branch=main", checkout.toString());
    git(checkout, "remote", "add", "origin", remote.toString());
    pushedCommit = commitAndPush(checkout, "older merge");
  }

  @Test
  @DisplayName("Should accept the failed push and name both commits when a newer push moved main")
  void shouldAcceptTheFailedPushAndNameBothCommitsWhenANewerPushMovedMain() throws Exception {
    var newer = directory.resolve("newer");
    git(directory, "clone", "--quiet", remote.toString(), newer.toString());
    var newerCommit = commitAndPush(newer, "newer merge");

    var result = runCheck();

    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(result.output().lines().filter(line -> line.startsWith("::notice")))
        .singleElement(InstanceOfAssertFactories.STRING)
        .contains(pushedCommit, newerCommit);
  }

  @Test
  @DisplayName("Should fail when main still points at the pushed commit")
  void shouldFailWhenMainStillPointsAtThePushedCommit() throws Exception {
    var result = runCheck();

    assertThat(result.exitCode()).as(result.output()).isNotZero();
    assertThat(result.output().lines().filter(line -> line.startsWith("::error")))
        .singleElement(InstanceOfAssertFactories.STRING)
        .contains(pushedCommit);
  }

  @Test
  @DisplayName("Should fail when the remote cannot be reached")
  void shouldFailWhenTheRemoteCannotBeReached() throws Exception {
    git(checkout, "remote", "set-url", "origin", directory.resolve("missing.git").toString());

    var result = runCheck();

    assertThat(result.exitCode()).as(result.output()).isNotZero();
    assertThat(result.output()).doesNotContain("::notice");
  }

  @Test
  @DisplayName("Should fail when the remote has no main branch")
  void shouldFailWhenTheRemoteHasNoMainBranch() throws Exception {
    git(remote, "update-ref", "-d", "refs/heads/main");

    var result = runCheck();

    assertThat(result.exitCode()).as(result.output()).isNotZero();
    assertThat(result.output()).doesNotContain("::notice");
  }

  private String commitAndPush(Path repository, String message) throws Exception {
    git(repository, "commit", "--quiet", "--allow-empty", "--message", message);
    git(repository, "push", "--quiet", "origin", "main");
    return git(repository, "rev-parse", "HEAD");
  }

  private String git(Path workingDirectory, String... arguments) throws Exception {
    var command = new ArrayList<>(List.of("git", "-c", "commit.gpgsign=false"));
    command.addAll(List.of(arguments));
    var builder = new ProcessBuilder(command).directory(workingDirectory.toFile());
    builder.environment().putAll(GIT_ENVIRONMENT);
    var process = builder.start();
    awaitCompletion(process, Duration.ofSeconds(10), "git " + arguments[0] + " completed");
    var errors = new String(process.getErrorStream().readAllBytes());
    assertThat(process.exitValue()).as(errors).isZero();
    return new String(process.getInputStream().readAllBytes()).strip();
  }

  private Result runCheck() throws Exception {
    var builder =
        new ProcessBuilder(
                "bash",
                Path.of(".github/scripts/require-main-moved.sh").toAbsolutePath().toString())
            .directory(checkout.toFile())
            .redirectErrorStream(true);
    builder.environment().putAll(GIT_ENVIRONMENT);
    var process = builder.start();
    awaitCompletion(process, Duration.ofSeconds(10), "main check completed");
    return new Result(process.exitValue(), new String(process.getInputStream().readAllBytes()));
  }

  private record Result(int exitCode, String output) {}
}
