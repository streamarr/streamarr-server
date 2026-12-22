package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@DisplayName("Preview Workflow Tests")
class PreviewWorkflowTest {

  private static final String REVISION = "a".repeat(40);
  private static final String IMAGE =
      "index.docker.io/streamarr/streamarr-server:build-123-2-x86_64";
  private static final Map<String, String> DOCKER_HUB_SECRETS =
      Map.of(
          "dockerhub-username", "${{ secrets.DOCKERHUB_USERNAME }}",
          "dockerhub-token", "${{ secrets.DOCKERHUB_TOKEN }}");

  @ParameterizedTest
  @CsvSource({
    "ci.yml, publish_snapshot, publish-image.yml",
    "publish-release.yml, validate_release, validate-release.yml",
    "publish-release.yml, publish_release, publish-image.yml",
    "preview.yml, authorize_preview, authorize-preview.yml",
    "preview.yml, publish_preview, publish-preview.yml",
    "preview-cleanup.yml, delete_preview_tag, preview-cleanup.yml"
  })
  @DisplayName("Should use one pinned revision when calling the shared image workflows")
  void shouldUseOnePinnedRevisionWhenCallingTheSharedImageWorkflows(
      String caller, String jobId, String sharedWorkflow) throws IOException {
    var authorization = job("preview.yml", "authorize_preview").get("uses").toString();
    var revision = authorization.substring(authorization.lastIndexOf('@') + 1);
    var workflows = "streamarr/streamarr-workflows/.github/workflows/";

    assertThat(revision).matches("[a-f0-9]{40}");
    assertThat(job(caller, jobId))
        .containsEntry("uses", workflows + sharedWorkflow + "@" + revision);
  }

  @Test
  @DisplayName("Should require shared authorization when a trusted PR comment requests a preview")
  void shouldRequireSharedAuthorizationWhenATrustedPrCommentRequestsAPreview() throws IOException {
    var workflow = yaml(".github/workflows/preview.yml");
    var jobs = map(workflow.get("jobs"));
    assertThat(jobs).containsOnlyKeys("authorize_preview", "build_preview", "publish_preview");
    var authorize = map(jobs.get("authorize_preview"));

    // SnakeYAML interprets the unquoted "on" key as true.
    assertThat(workflow)
        .containsEntry(true, Map.of("issue_comment", Map.of("types", List.of("created"))));
    assertThat(authorize)
        .containsOnlyKeys("if", "permissions", "uses")
        .containsEntry("permissions", Map.of("pull-requests", "read"));
    assertThat(authorize.get("if").toString())
        .isEqualToNormalizingWhitespace(
            """
            github.event.issue.pull_request
            && github.event.comment.body == '/deploy-preview'
            && contains(fromJSON('["OWNER","MEMBER","COLLABORATOR"]'), github.event.comment.author_association)
            """);
  }

  @Test
  @DisplayName("Should limit the build to thirty minutes when preparing a preview image")
  void shouldLimitTheBuildToThirtyMinutesWhenPreparingAPreviewImage() throws IOException {
    var jobs = map(yaml(".github/workflows/preview.yml").get("jobs"));
    assertThat(map(jobs.get("build_preview"))).containsEntry("timeout-minutes", 30);
  }

  @Test
  @DisplayName("Should build without write access or secrets when preparing a preview image")
  void shouldBuildWithoutWriteAccessOrSecretsWhenPreparingAPreviewImage() throws IOException {
    var workflow = yaml(".github/workflows/preview.yml");
    var build = map(map(workflow.get("jobs")).get("build_preview"));

    assertThat(workflow).doesNotContainKeys("env", "concurrency");
    assertThat(map(workflow.get("permissions"))).isEmpty();
    assertThat(build)
        .containsEntry("needs", "authorize_preview")
        .containsEntry("permissions", Map.of("contents", "read"))
        .doesNotContainKeys("if", "environment", "continue-on-error", "concurrency");
    assertThat(build.toString()).doesNotContainIgnoringCase("secrets");
    assertThat(listOfMaps(build.get("steps")))
        .noneMatch(step -> step.containsKey("continue-on-error") || step.containsKey("if"));
  }

  @Test
  @DisplayName("Should avoid PR actions and shared caches when building a preview")
  void shouldAvoidPrActionsAndSharedCachesWhenBuildingAPreview() throws IOException {
    var actions = actionReferences(buildSteps());
    assertThat(actions).hasSize(3);
    assertThat(actions.getFirst()).matches("actions/checkout@[a-f0-9]{40}");
    assertThat(actions.get(1)).isEqualTo("$/.github/actions/pack-build");
    assertThat(actions.getLast()).matches("actions/upload-artifact@[a-f0-9]{40}");

    var pack = yaml(".github/actions/pack-build/action.yml");
    var nestedActions = actionReferences(listOfMaps(map(pack.get("runs")).get("steps")));
    assertThat(nestedActions)
        .singleElement()
        .asString()
        .matches("buildpacks/github-actions/setup-pack@[a-f0-9]{40}");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "main",
        "refs/pull/42/head",
        "abc1234",
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa!"
      })
  @DisplayName("Should stop before checkout when authorization returns no full revision")
  void shouldStopBeforeCheckoutWhenAuthorizationReturnsNoFullRevision(
      String revision, @TempDir Path directory) throws Exception {
    assertThat(checkRevision(directory, revision)).isNotZero();
  }

  @Test
  @DisplayName("Should build the authorized commit when the checkout matches the PR head")
  void shouldBuildTheAuthorizedCommitWhenTheCheckoutMatchesThePrHead(@TempDir Path directory)
      throws Exception {
    var revision = "a".repeat(40);
    assertThat(checkRevision(directory, revision)).isZero();
    Files.writeString(directory.resolve("HEAD"), revision);
    assertThat(checkHead(directory, revision)).isZero();
    var pack = stepWithId(buildSteps(), "package");
    assertThat(map(pack.get("with")))
        .containsOnly(Map.entry("image-version", "${{ env.PREVIEW_REVISION }}"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"})
  @DisplayName("Should stop before Pack when the checkout differs from the authorized revision")
  void shouldStopBeforePackWhenTheCheckoutDiffersFromTheAuthorizedRevision(
      String head, @TempDir Path directory) throws Exception {
    if (!head.isEmpty()) {
      Files.writeString(directory.resolve("HEAD"), head);
    }

    assertThat(checkHead(directory, "a".repeat(40))).isNotZero();
  }

  @Test
  @DisplayName("Should delegate publication with only PR write access when the build succeeds")
  void shouldDelegatePublicationWithOnlyPrWriteAccessWhenTheBuildSucceeds() throws IOException {
    var workflow = yaml(".github/workflows/preview.yml");
    var jobs = map(workflow.get("jobs"));
    var publish = map(jobs.get("publish_preview"));

    assertThat(publish)
        .containsOnlyKeys("needs", "permissions", "uses", "secrets")
        .containsEntry("needs", "build_preview")
        .containsEntry("secrets", DOCKER_HUB_SECRETS);
    assertThat(map(publish.get("permissions"))).containsOnly(Map.entry("pull-requests", "write"));
  }

  @Test
  @DisplayName("Should delegate cleanup without GitHub permissions when a pull request closes")
  void shouldDelegateCleanupWithoutGithubPermissionsWhenAPullRequestCloses() throws IOException {
    var workflow = yaml(".github/workflows/preview-cleanup.yml");
    var jobs = map(workflow.get("jobs"));

    assertThat(workflow)
        .containsEntry(true, Map.of("pull_request", Map.of("types", List.of("closed"))))
        .doesNotContainKey("concurrency");
    assertThat(map(workflow.get("permissions"))).isEmpty();
    assertThat(jobs).hasSize(1);
    var cleanup = map(jobs.values().iterator().next());
    assertThat(cleanup)
        .containsOnlyKeys("if", "uses", "secrets")
        .containsEntry("if", "github.event.pull_request.head.repo.full_name == github.repository")
        .containsEntry("secrets", DOCKER_HUB_SECRETS);
  }

  @Test
  @DisplayName("Should upload the current amd64 image when Pack verification succeeds")
  void shouldUploadTheCurrentAmd64ImageWhenPackVerificationSucceeds(@TempDir Path directory)
      throws Exception {
    var result = archive(directory, IMAGE, "linux/amd64:" + REVISION);

    assertThat(result).isZero();
    var upload = buildSteps().getLast();
    assertThat(upload.get("uses").toString()).startsWith("actions/upload-artifact@");
    var inputs = map(upload.get("with"));
    assertThat(inputs)
        .containsEntry("name", "preview-image")
        .containsEntry("if-no-files-found", "error");
    var path =
        Path.of(inputs.get("path").toString().replace("${{ runner.temp }}", directory.toString()));
    assertThat(path).isEqualTo(directory.resolve("preview-image.tar")).hasContent(IMAGE);
  }

  @ParameterizedTest
  @ValueSource(strings = {"build-123-1-x86_64", "build-123-2-aarch64", "latest"})
  @DisplayName("Should withhold the archive when Pack verified a different image")
  void shouldWithholdTheArchiveWhenPackVerifiedADifferentImage(String tag, @TempDir Path directory)
      throws Exception {
    var result =
        archive(
            directory,
            "index.docker.io/streamarr/streamarr-server:" + tag,
            "linux/amd64:" + REVISION);

    assertThat(result).isNotZero();
    assertThat(directory.resolve("preview-image.tar")).doesNotExist();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "linux/amd64:",
        "linux/amd64:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        "linux/amd64:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\\n",
        "linux/amd64:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\\u0000",
        "linux/arm64:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
      })
  @DisplayName("Should withhold the archive when the image platform or revision is wrong")
  void shouldWithholdTheArchiveWhenTheImagePlatformOrRevisionIsWrong(
      String metadata, @TempDir Path directory) throws Exception {
    var result = archive(directory, IMAGE, metadata);

    assertThat(result).isNotZero();
    assertThat(directory.resolve("preview-image.tar")).doesNotExist();
  }

  private static Map<String, Object> job(String workflow, String name) throws IOException {
    return map(map(yaml(".github/workflows/" + workflow).get("jobs")).get(name));
  }

  private static List<String> actionReferences(List<Map<String, Object>> steps) {
    return steps.stream()
        .filter(step -> step.containsKey("uses"))
        .map(step -> step.get("uses").toString())
        .toList();
  }

  private static List<Map<String, Object>> buildSteps() throws IOException {
    return listOfMaps(
        map(map(yaml(".github/workflows/preview.yml").get("jobs")).get("build_preview"))
            .get("steps"));
  }

  private static Map<String, Object> stepWithId(List<Map<String, Object>> steps, String id) {
    return steps.stream().filter(step -> id.equals(step.get("id"))).findFirst().orElseThrow();
  }

  private static int checkRevision(Path directory, String revision) throws Exception {
    var build = map(map(yaml(".github/workflows/preview.yml").get("jobs")).get("build_preview"));
    var steps = listOfMaps(build.get("steps"));
    var checkout = steps.get(1);
    assertThat(checkout.get("uses").toString()).startsWith("actions/checkout@");
    var authorized = "${{ needs.authorize_preview.outputs.revision }}";
    assertThat(map(build.get("env"))).containsEntry("PREVIEW_REVISION", authorized);
    assertThat(map(checkout.get("with")))
        .containsOnly(Map.entry("ref", authorized), Map.entry("persist-credentials", false));
    return run(
        directory, steps.getFirst().get("run").toString(), Map.of("PREVIEW_REVISION", revision));
  }

  private static int checkHead(Path directory, String revision) throws Exception {
    var git =
        """
        git() {
          [[ "$*" == 'rev-parse HEAD' ]] || return 1
          cat HEAD
        }
        """;
    var steps = buildSteps();
    assertThat(steps.get(2)).containsKey("run");
    assertThat(steps.indexOf(stepWithId(steps, "package"))).isGreaterThan(2);
    return run(
        directory,
        git + steps.get(2).get("run"),
        Map.of("PREVIEW_REVISION", revision, "GITHUB_SHA", "c".repeat(40)));
  }

  private static int archive(Path directory, String verifiedImage, String metadata)
      throws Exception {
    var steps = buildSteps();
    var pack = stepWithId(steps, "package");
    assertThat(pack).containsEntry("uses", "$/.github/actions/pack-build");
    var archive =
        steps.stream()
            .filter(
                step -> step.get("env") instanceof Map<?, ?> env && env.containsKey("BUILD_IMAGE"))
            .findFirst()
            .orElseThrow();
    assertThat(steps).containsSubsequence(pack, archive);
    assertThat(map(archive.get("env")))
        .containsEntry("BUILD_IMAGE", "${{ steps.package.outputs.image }}");

    // The label is JSON-escaped in each case so that it can include a NUL byte.
    var label = '"' + metadata.substring(metadata.indexOf(':') + 1) + '"';
    Files.writeString(directory.resolve("label.json"), label);
    Files.writeString(
        directory.resolve("label"), new ObjectMapper().readValue(label, String.class));
    var docker =
        """
        docker() {
          [[ "$5" == "$LOCAL_IMAGE" ]] || return 1
          case "$1 $2" in
            'image inspect')
              local platform='{{.Os}}/{{.Architecture}}'
              local field='index .Config.Labels "org.opencontainers.image.revision"'
              local template="{{$field}}" value=label
              if [[ "$4" == *"{{json ($field)}}"* ]]; then
                template="{{json ($field)}}" value=label.json
              fi
              local format=${4/"$platform"/$IMAGE_PLATFORM}
              printf '%s' "${format%%"$template"*}"
              cat "$value"
              printf '%s\n' "${format#*"$template"}"
              ;;
            'image save') printf '%s' "$5" > "$4" ;;
            *) return 23 ;;
          esac
        }
        """;
    return run(
        directory,
        docker + archive.get("run"),
        Map.of(
            "BUILD_IMAGE",
            verifiedImage,
            "LOCAL_IMAGE",
            verifiedImage,
            "IMAGE_PLATFORM",
            metadata.substring(0, metadata.indexOf(':')),
            "PREVIEW_REVISION",
            REVISION));
  }

  private static int run(Path directory, String script, Map<String, String> inputs)
      throws Exception {
    var command = new ProcessBuilder("bash", "-e", "-c", script);
    command.directory(directory.toFile());
    var environment = command.environment();
    environment.clear();
    environment.put("GITHUB_REPOSITORY", "streamarr/streamarr-server");
    environment.put("GITHUB_RUN_ID", "123");
    environment.put("GITHUB_RUN_ATTEMPT", "2");
    environment.put("RUNNER_TEMP", directory.toString());
    environment.putAll(inputs);
    var process = command.start();
    try {
      assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
      return process.exitValue();
    } finally {
      process.destroyForcibly();
    }
  }

  private static Map<Object, Object> yaml(String file) throws IOException {
    try (var input = Files.newInputStream(Path.of(file))) {
      return new Yaml().load(input);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value) {
    return (Map<String, Object>) value;
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> listOfMaps(Object value) {
    return (List<Map<String, Object>>) value;
  }
}
