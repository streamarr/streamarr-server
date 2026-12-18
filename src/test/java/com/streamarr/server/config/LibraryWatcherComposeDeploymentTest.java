package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.config.observability.ComposeFile;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Compose library watcher deployment tests")
class LibraryWatcherComposeDeploymentTest {

  private static final String LIBRARY_WATCHER = "library-watcher";
  private static final String SERVER = "streamarr-server";
  private static final String MEDIA_PATH = "STREAMARR_MEDIA_PATH";
  private static final Pattern RELEASED_IMAGE =
      Pattern.compile("streamarr/streamarr-library-watcher:\\d+\\.\\d+\\.\\d+@sha256:[0-9a-f]{64}");
  private static final Pattern VARIABLE = Pattern.compile("\\$\\{(?<name>[A-Za-z_][A-Za-z0-9_]*)");

  @Test
  @DisplayName(
      "Should connect the library watcher to the server's NATS server when Compose starts the"
          + " library watcher")
  void shouldConnectTheLibraryWatcherToTheServersNatsServerWhenComposeStartsTheLibraryWatcher() {
    assertThat(natsUrlOf(LIBRARY_WATCHER))
        .isEqualTo("nats://nats:4222")
        .isEqualTo(natsUrlOf(SERVER));
  }

  @Test
  @DisplayName(
      "Should start the library watcher after NATS when Compose starts the library watcher")
  void shouldStartTheLibraryWatcherAfterNatsWhenComposeStartsTheLibraryWatcher() {
    assertThat(ComposeFile.service(LIBRARY_WATCHER).path("depends_on").has("nats"))
        .as("Compose starts the library watcher after NATS only when it depends on NATS")
        .isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "/srv/example-media"})
  @DisplayName(
      "Should mount only the server's media library read-only at the server's path when Compose"
          + " starts the library watcher")
  void
      shouldMountOnlyTheServersMediaLibraryReadOnlyAtTheServersPathWhenComposeStartsTheLibraryWatcher(
          String mediaPath) {
    var variables = Map.of(MEDIA_PATH, mediaPath);
    var serverMedia =
        mountsOf(SERVER, variables).stream()
            .filter(mount -> mount.split(":")[1].equals("/media"))
            .toList();

    assertThat(serverMedia).singleElement().asString().endsWith(":/media:ro");
    assertThat(mountsOf(LIBRARY_WATCHER, variables)).isEqualTo(serverMedia);
  }

  @Test
  @DisplayName(
      "Should run as the user that owns the server's storage when Compose starts the library"
          + " watcher")
  void shouldRunAsTheUserThatOwnsTheServersStorageWhenComposeStartsTheLibraryWatcher() {
    var storageOwner = ComposeFile.service("prepare-storage").path("entrypoint").path(1);

    assertThat(ComposeFile.service(LIBRARY_WATCHER).path("user").asString())
        .isEqualTo("1002:1001")
        .isEqualTo(storageOwner.asString());
  }

  @Test
  @DisplayName(
      "Should run a released library watcher image pinned to its digest when Compose starts the"
          + " library watcher")
  void shouldRunAReleasedLibraryWatcherImagePinnedToItsDigestWhenComposeStartsTheLibraryWatcher() {
    assertThat(ComposeFile.image(LIBRARY_WATCHER)).matches(RELEASED_IMAGE);
  }

  @Test
  @DisplayName(
      "Should read only variables that the server already reads when Compose starts the library"
          + " watcher")
  void shouldReadOnlyVariablesThatTheServerAlreadyReadsWhenComposeStartsTheLibraryWatcher() {
    assertThat(variablesOf(LIBRARY_WATCHER))
        .as("variables that a ServerAdmin would have to learn for the library watcher")
        .isSubsetOf(variablesOf(SERVER));
  }

  private static String natsUrlOf(String service) {
    return ComposeFile.service(service).path("environment").path("NATS_URL").asString();
  }

  private static List<String> mountsOf(String service, Map<String, String> variables) {
    return ComposeFile.service(service).path("volumes").values().stream()
        .map(mount -> ComposeFile.withVariables(mount.asString(), variables))
        .toList();
  }

  private static Set<String> variablesOf(String service) {
    return VARIABLE
        .matcher(ComposeFile.service(service).toString())
        .results()
        .map(variable -> variable.group("name"))
        .collect(Collectors.toSet());
  }
}
