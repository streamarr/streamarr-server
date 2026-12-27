package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;

@Tag("UnitTest")
@DisplayName("Pack Build Action Tests")
class PackBuildActionTest {

  @TempDir private Path directory;

  @Test
  @DisplayName("Should expose a verified local image when the native checks pass")
  void shouldExposeVerifiedLocalImageWhenNativeChecksPass() throws Exception {
    var command = build();

    var result = run(command);

    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(directory.resolve("registry-image")).doesNotExist();
    assertThat(directory.resolve(".github/actions")).doesNotExist();
    assertThat(Files.readString(directory.resolve("outputs")))
        .isEqualTo("image=index.docker.io/streamarr/streamarr-server:build-10-1-x86_64\n");
  }

  @Test
  @DisplayName("Should use Paketo's own cache when the runner has no Maven downloads")
  void shouldUsePaketosOwnCacheWhenTheRunnerHasNoMavenDownloads() throws Exception {
    var result = run(build());

    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(Files.readAllLines(directory.resolve("pack-arguments"))).doesNotContain("--volume");
  }

  @ParameterizedTest
  @ValueSource(strings = {"wrapper/dists/maven", "repository/plugin.jar"})
  @DisplayName("Should reuse the available download when only one Maven cache is restored")
  void shouldReuseTheAvailableDownloadWhenOnlyOneMavenCacheIsRestored(String path)
      throws Exception {
    var download = directory.resolve(".m2").resolve(path);
    Files.createDirectories(download.getParent());
    Files.writeString(download, "cached");

    var result = run(build());

    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(mountedCache().resolve(path)).hasContent("cached");
  }

  @Test
  @DisplayName("Should share only Maven downloads when the runner restores a cache")
  void shouldShareOnlyMavenDownloadsWhenTheRunnerRestoresACache() throws Exception {
    var home = directory.resolve(".m2");
    Files.createDirectories(home.resolve("wrapper/dists"));
    Files.createDirectories(home.resolve("repository"));
    Files.writeString(home.resolve("wrapper/dists/maven"), "distribution");
    Files.writeString(home.resolve("repository/plugin.jar"), "plugin");
    Files.writeString(home.resolve("settings.xml"), "private");
    Files.writeString(home.resolve("wrapper/settings.xml"), "private");

    var result = run(build());

    assertThat(result.exitCode()).as(result.output()).isZero();
    var mounted = mountedCache();
    assertThat(mounted.resolve("wrapper/dists/maven")).hasContent("distribution");
    assertThat(mounted.resolve("repository/plugin.jar")).hasContent("plugin");
    assertThat(mounted.resolve("settings.xml")).doesNotExist();
    assertThat(mounted.resolve("wrapper/settings.xml")).doesNotExist();
    Files.writeString(mounted.resolve("repository/plugin.jar"), "builder changes");
    assertThat(home.resolve("repository/plugin.jar")).hasContent("plugin");
  }

  @Test
  @DisplayName("Should default the runtime locale to UTF-8 when building the server image")
  void shouldDefaultRuntimeLocaleToUtf8WhenBuildingServerImage() throws Exception {
    var command = build();

    var result = run(command);

    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(Files.readAllLines(directory.resolve("pack-arguments")))
        .containsSequence("--env", "BPE_DEFAULT_LANG=C.UTF-8");
  }

  @Test
  @DisplayName("Should put the direct memory limit before an operator's JVM options")
  void shouldPutDirectMemoryLimitBeforeOperatorsJvmOptions() throws Exception {
    var command = build();

    var result = run(command);

    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(Files.readAllLines(directory.resolve("pack-arguments")))
        .containsSequence(
            "--env", "BPE_PREPEND_JAVA_TOOL_OPTIONS=-XX:MaxDirectMemorySize=256M",
            "--env", "BPE_DELIM_JAVA_TOOL_OPTIONS= ");
  }

  @ParameterizedTest
  @ValueSource(strings = {"server", "cedar", "metaspace", "direct-memory"})
  @DisplayName("Should leave the registry untouched when a native image check fails")
  void shouldLeaveRegistryUntouchedWhenNativeImageCheckFails(String failedCheck) throws Exception {
    var command = build();
    command.environment().put("FAILED_CHECK", failedCheck);

    var result = run(command);

    assertThat(result.exitCode()).as(result.output()).isEqualTo(23);
    assertThat(directory.resolve("registry-image")).doesNotExist();
    assertThat(directory.resolve("outputs")).doesNotExist();
  }

  @Test
  @DisplayName("Should keep the runner's Docker settings when switching to the classic image store")
  void shouldKeepTheRunnersDockerSettingsWhenSwitchingToTheClassicImageStore() throws Exception {
    Files.createDirectories(daemonConfig().getParent());
    Files.writeString(
        daemonConfig(),
        """
        {"exec-opts": ["native.cgroupdriver=cgroupfs"], "features": {"buildkit": true}}
        """);

    var result = run(useClassicImageStore());

    assertThat(result.exitCode()).as(result.output()).isZero();
    Map<String, Object> settings = new Yaml().load(Files.readString(daemonConfig()));
    assertThat(settings)
        .containsOnly(
            Map.entry("exec-opts", List.of("native.cgroupdriver=cgroupfs")),
            Map.entry("features", Map.of("buildkit", true, "containerd-snapshotter", false)));
    assertThat(Files.readAllLines(directory.resolve("systemctl-calls")))
        .containsExactly("restart docker");
  }

  @Test
  @DisplayName("Should configure the classic image store when the runner has no Docker settings")
  void shouldConfigureTheClassicImageStoreWhenTheRunnerHasNoDockerSettings() throws Exception {
    var result = run(useClassicImageStore());

    assertThat(result.exitCode()).as(result.output()).isZero();
    Map<String, Object> settings = new Yaml().load(Files.readString(daemonConfig()));
    assertThat(settings)
        .containsOnly(Map.entry("features", Map.of("containerd-snapshotter", false)));
  }

  @Test
  @DisplayName("Should fail when Docker still stores images in containerd after restarting")
  void shouldFailWhenDockerStillStoresImagesInContainerdAfterRestarting() throws Exception {
    var command = useClassicImageStore();
    command.environment().put("DOCKER_IGNORES_CONFIG", "true");

    var result = run(command);

    assertThat(result.exitCode()).as(result.output()).isNotZero();
  }

  // A fake Docker that reports the containerd image store until a restart finds the classic store
  // configured, unless DOCKER_IGNORES_CONFIG makes it keep containerd.
  private ProcessBuilder useClassicImageStore() throws Exception {
    stub("sudo", "exec \"$@\"\n");
    stub(
        "systemctl",
        """
        printf '%s\\n' "$*" >> systemctl-calls
        [ "${DOCKER_IGNORES_CONFIG:-false}" = false ] || exit 0
        if jq -e '.features["containerd-snapshotter"] == false' "$DAEMON_CONFIG" >/dev/null; then
          printf '[["Backing Filesystem","extfs"]]' > driver-status
        fi
        """);
    stub(
        "docker",
        """
        case "$*" in
          *DriverStatus*) cat driver-status ;;
          *) echo 'Docker 29.4.2 stores images with overlay2' ;;
        esac
        """);
    Files.writeString(
        directory.resolve("driver-status"), "[[\"driver-type\",\"io.containerd.snapshotter.v1\"]]");
    var command =
        new ProcessBuilder(
            Path.of(".github/actions/pack-build/use-classic-image-store.sh")
                .toAbsolutePath()
                .toString(),
            daemonConfig().toString());
    command.directory(directory.toFile());
    command.environment().put("PATH", directory + ":" + System.getenv("PATH"));
    command.environment().put("DAEMON_CONFIG", daemonConfig().toString());
    return command;
  }

  private Path daemonConfig() {
    return directory.resolve("etc/docker/daemon.json");
  }

  private Path mountedCache() throws Exception {
    var arguments = Files.readAllLines(directory.resolve("pack-arguments"));
    assertThat(arguments).containsOnlyOnce("--volume");
    var volume = arguments.get(arguments.indexOf("--volume") + 1);
    assertThat(volume).endsWith(":/home/cnb/.m2:rw");
    return Path.of(volume.split(":")[0]);
  }

  private ProcessBuilder build() throws Exception {
    stub(
        "pack",
        """
        printf '%s\\n' "$@" > pack-arguments
        for argument in "$@"; do
          if [ "$argument" = --publish ]; then touch registry-image; fi
        done
        touch local-image
        """);
    stub("git", "printf '%040d' 1\n");
    stub("uname", "echo x86_64\n");
    for (var check : List.of("server", "cedar", "metaspace", "direct-memory")) {
      stub(
          "workflow-action/verify-" + check + "-image.sh",
          "[ -f local-image ] || exit 24\n[ \"${FAILED_CHECK:-}\" != " + check + " ] || exit 23\n");
    }

    Map<String, Object> action =
        new Yaml().load(Files.readString(Path.of(".github/actions/pack-build/action.yml")));
    var steps = (List<?>) ((Map<?, ?>) action.get("runs")).get("steps");
    var script =
        steps.stream()
            .map(step -> (Map<?, ?>) step)
            .filter(step -> "Build with pack CLI".equals(step.get("name")))
            .findFirst()
            .orElseThrow()
            .get("run")
            .toString();
    var command = new ProcessBuilder("bash", "-euo", "pipefail", "-c", script);
    command.directory(directory.toFile());
    command.environment().put("HOME", directory.toString());
    command.environment().put("RUNNER_TEMP", directory.toString());
    command
        .environment()
        .putAll(
            Map.of(
                "PATH", directory + ":" + System.getenv("PATH"),
                "INPUT_PUBLISH", "true",
                "ACTION_PATH", directory.resolve("workflow-action").toString(),
                "INPUT_IMAGE_VERSION", "1.2.3-SNAPSHOT",
                "GITHUB_RUN_ID", "10",
                "GITHUB_RUN_ATTEMPT", "1",
                "GITHUB_SERVER_URL", "https://github.com",
                "GITHUB_REPOSITORY", "streamarr/streamarr-server",
                "GITHUB_OUTPUT", directory.resolve("outputs").toString()));
    return command;
  }

  private void stub(String name, String content) throws Exception {
    var file = directory.resolve(name);
    Files.createDirectories(file.getParent());
    Files.writeString(file, "#!/bin/sh\nset -eu\n" + content);
    assertThat(file.toFile().setExecutable(true)).isTrue();
  }

  private Result run(ProcessBuilder command) throws Exception {
    var log = directory.resolve("command.log");
    var process = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
    assertThat(process.waitFor(10, TimeUnit.SECONDS)).as("Pack command completed").isTrue();
    return new Result(process.exitValue(), Files.readString(log));
  }

  private record Result(int exitCode, String output) {}
}
