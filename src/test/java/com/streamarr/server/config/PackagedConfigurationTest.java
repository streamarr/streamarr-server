package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerProperties;
import com.streamarr.server.properties.Argon2Properties;
import com.streamarr.server.properties.GraphQlHttpProperties;
import com.streamarr.server.properties.SchedulerPollingProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.properties.SubtitleExtractionProperties;
import io.swagger.v3.oas.models.OpenAPI;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.webmvc.autoconfigure.WebMvcProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.util.unit.DataSize;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@DisplayName("Packaged Configuration Tests")
class PackagedConfigurationTest {

  private static final int MIN_MEMORY_KIB = 19_456;
  private static final int MIN_ITERATIONS = 2;
  private static final int MIN_PARALLELISM = 1;

  private static final ApplicationContextRunner CONTEXT_RUNNER =
      new ApplicationContextRunner()
          .withInitializer(new ConfigDataApplicationContextInitializer())
          .withUserConfiguration(PackagedConfiguration.class);

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(Argon2Properties.class)
  static class PackagedConfiguration {}

  /**
   * The packaged artifact must never choose its own runtime profile: a default boot that silently
   * activates dev would seed a known admin credential on every fresh install. Dev is activated by
   * the spring-boot-maven-plugin run configuration instead.
   */
  @Test
  @DisplayName("Should not activate any profile when packaged configuration loads")
  void shouldNotActivateAnyProfileWhenPackagedConfigurationLoads() throws IOException {
    try (var input = Files.newInputStream(Path.of("src/main/resources/application.yml"))) {
      Map<String, Object> root = new Yaml().load(input);

      @SuppressWarnings("unchecked")
      var spring = (Map<String, Object>) root.get("spring");

      assertThat(spring).doesNotContainKey("profiles");
    }
  }

  /**
   * The OpenAPI document is a development artifact: the packaged boot never serves it, so the
   * pinned docs/openapi.json is the only copy a client reads and the REST surface stays
   * undiscoverable.
   */
  @Test
  @DisplayName("Should not publish the OpenAPI document when packaged configuration loads")
  void shouldNotPublishOpenApiDocumentWhenPackagedConfigurationLoads() {
    CONTEXT_RUNNER
        .withUserConfiguration(OpenApiConfiguration.class)
        .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(OpenAPI.class));
  }

  /**
   * GraphQL over HTTP runs as an asynchronous request, which the servlet container ends at the
   * request timeout. createStreamSession may wait the whole probe wait limit and then still has to
   * start the stream session, so the limit takes at most half of the request timeout.
   */
  @Test
  @DisplayName(
      "Should leave half of the GraphQL request timeout for session start when packaged"
          + " configuration loads")
  void shouldLeaveHalfOfTheGraphQlRequestTimeoutForSessionStartWhenPackagedConfigurationLoads() {
    CONTEXT_RUNNER
        .withUserConfiguration(RequestTimeoutConfiguration.class)
        .run(context -> {
          var requestTimeout =
              context.getBean(WebMvcProperties.class).getAsync().getRequestTimeout();
          var probeWaitLimit = context.getBean(StreamingProperties.class).probeWaitLimit();

          assertThat(requestTimeout).isNotNull();
          assertThat(probeWaitLimit.multipliedBy(2)).isLessThanOrEqualTo(requestTimeout);
        });
  }

  // One mutation can wait for a probe and then for a full worker to make room (ADR 0089).
  @Test
  @DisplayName(
      "Should give a GraphQL request more time than its two longest waits when packaged"
          + " configuration loads")
  void shouldGiveAGraphQlRequestMoreTimeThanItsTwoLongestWaitsWhenPackagedConfigurationLoads() {
    CONTEXT_RUNNER
        .withUserConfiguration(RequestTimeoutConfiguration.class)
        .run(context -> {
          var requestTimeout =
              context.getBean(WebMvcProperties.class).getAsync().getRequestTimeout();
          var streaming = context.getBean(StreamingProperties.class);
          var waitForRoom =
              streaming.producerStallThreshold().plus(streaming.targetSegmentDuration());

          assertThat(requestTimeout).isGreaterThan(streaming.probeWaitLimit().plus(waitForRoom));
        });
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties({WebMvcProperties.class, StreamingProperties.class})
  static class RequestTimeoutConfiguration {}

  @ParameterizedTest
  @CsvSource({"'', PT5S", "PROBE_POLLING_INTERVAL=2s, PT2S"})
  @DisplayName(
      "Should poll for probes at the packaged or configured interval and leave stored work to the"
          + " scheduler checks when packaged configuration loads")
  void shouldPollForProbesAtTheIntervalAndLeaveStoredWorkToTheChecksWhenPackagedConfigurationLoads(
      String setting, Duration pollingInterval) {
    CONTEXT_RUNNER
        .withUserConfiguration(ProbeSchedulerConfiguration.class)
        .withPropertyValues(setting)
        .run(context -> {
          var properties = context.getBean(DbSchedulerProperties.class);

          assertThat(properties.getPollingInterval()).isEqualTo(pollingInterval);
          assertThat(properties.isImmediateExecutionEnabled()).isFalse();
        });
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(DbSchedulerProperties.class)
  static class ProbeSchedulerConfiguration {}

  // The keyframe packet scan, subtitle extraction, library operation and both artwork schedulers.
  @ParameterizedTest
  @CsvSource({"'', PT30S", "SCHEDULER_POLLING_INTERVAL=45s, PT45S"})
  @DisplayName(
      "Should poll for every other scheduler's work at the packaged or configured shared interval"
          + " when packaged configuration loads")
  void shouldPollForEveryOtherSchedulersWorkAtTheSharedIntervalWhenPackagedConfigurationLoads(
      String setting, Duration pollingInterval) {
    CONTEXT_RUNNER
        .withUserConfiguration(EverySchedulerConfiguration.class)
        .withPropertyValues(setting)
        .run(context -> {
          var properties =
              SharedSchedulerSettings.bind(
                  context.getEnvironment(), context.getBean(SchedulerPollingProperties.class));

          assertThat(properties.getPollingInterval()).isEqualTo(pollingInterval);
          assertThat(properties.isImmediateExecutionEnabled()).isFalse();
          assertThat(context.getBean(DbSchedulerProperties.class).getPollingInterval())
              .as("The probe scheduler's own interval")
              .isEqualTo(Duration.ofSeconds(5));
        });
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties({DbSchedulerProperties.class, SchedulerPollingProperties.class})
  static class EverySchedulerConfiguration {}

  @Test
  @DisplayName(
      "Should give each subtitle extraction attempt six hours when packaged configuration loads")
  void shouldGiveEachSubtitleExtractionAttemptSixHoursWhenPackagedConfigurationLoads() {
    CONTEXT_RUNNER
        .withUserConfiguration(SubtitleExtractionConfiguration.class)
        .run(context ->
            assertThat(context.getBean(SubtitleExtractionProperties.class).timeout())
                .isEqualTo(Duration.ofHours(6)));
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(SubtitleExtractionProperties.class)
  static class SubtitleExtractionConfiguration {}

  @ParameterizedTest
  @CsvSource({"'', 256KB", "GRAPHQL_HTTP_REQUEST_BODY_LIMIT=512KB, 512KB"})
  @DisplayName(
      "Should limit GraphQL request bodies to the packaged or configured size when packaged"
          + " configuration loads")
  void shouldLimitGraphQlRequestBodiesToPackagedOrConfiguredSizeWhenPackagedConfigurationLoads(
      String setting, String limit) {
    CONTEXT_RUNNER
        .withInitializer(PackagedConfigurationTest::withoutProcessOverrides)
        .withUserConfiguration(GraphQlHttpConfiguration.class)
        .withPropertyValues(setting)
        .run(context ->
            assertThat(context.getBean(GraphQlHttpProperties.class).requestBodyLimit())
                .isEqualTo(DataSize.parse(limit)));
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(GraphQlHttpProperties.class)
  static class GraphQlHttpConfiguration {}

  // Drops the build's environment and system properties: only the packaged files and the test's
  // own setting remain.
  private static void withoutProcessOverrides(ConfigurableApplicationContext context) {
    var sources = context.getEnvironment().getPropertySources();
    sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
    sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
  }

  @Test
  @DisplayName("Should ship Argon2 defaults that meet the OWASP floor")
  void shouldShipArgon2DefaultsThatMeetOwaspFloor() {
    CONTEXT_RUNNER.run(context -> {
      assertThat(context).hasNotFailed();
      var properties = context.getBean(Argon2Properties.class);

      assertThat(properties.memoryKib()).isGreaterThanOrEqualTo(MIN_MEMORY_KIB);
      assertThat(properties.iterations()).isGreaterThanOrEqualTo(MIN_ITERATIONS);
      assertThat(properties.parallelism()).isGreaterThanOrEqualTo(MIN_PARALLELISM);
    });
  }

  @Test
  @DisplayName("Should launch Procfile process types through the procfile buildpack when packaged")
  void shouldLaunchProcfileProcessTypesThroughProcfileBuildpackWhenPackaged() throws IOException {
    var buildAction = Files.readString(Path.of(".github/actions/pack-build/action.yml"));

    assertThat(buildAction)
        .contains("--buildpack paketo-buildpacks/procfile", "BP_INCLUDE_FILES=Procfile");
  }

  @Test
  @DisplayName("Should run Cedar verification when each package image is built")
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  void shouldRunCedarVerificationWhenEachPackageImageIsBuilt() throws IOException {
    var action = yaml(".github/actions/pack-build/action.yml");
    var buildStep =
        stepNamed(listOfMaps(map(action.get("runs")).get("steps")), "Build with pack CLI");
    var buildCommand = (String) buildStep.get("run");
    var verifyScript =
        Files.readString(Path.of(".github/actions/pack-build/verify-cedar-image.sh"));

    assertThat(buildCommand)
        .contains("\"${ACTION_PATH}/verify-cedar-image.sh\" \"${build_image}\"");
    assertThat(verifyScript)
        .contains(
            "--enable-native-access=ALL-UNNAMED",
            "-Dloader.main=com.streamarr.server.services.authorization.cedar"
                + ".CedarEngineSelfCheckLauncher",
            "Cedar self-check passed: permittedAllowed=true strangerDenied=true");
    assertThat(Path.of(".github/actions/pack-build/verify-cedar-image.sh")).isExecutable();
  }

  @Test
  @DisplayName("Should switch Docker to its classic image store when Pack builds an image")
  void shouldSwitchDockerToItsClassicImageStoreWhenPackBuildsAnImage() throws IOException {
    var action = yaml(".github/actions/pack-build/action.yml");
    var steps = listOfMaps(map(action.get("runs")).get("steps"));
    var switchStep = stepNamed(steps, "Use Docker's classic image store");

    assertThat(steps.stream().map(step -> step.get("name")).toList())
        .startsWith("Use Docker's classic image store", "Install pack CLI", "Build with pack CLI");
    assertThat(switchStep.get("run").toString().strip())
        .isEqualTo("\"${ACTION_PATH}/use-classic-image-store.sh\" /etc/docker/daemon.json");
    assertThat(map(switchStep.get("env")))
        .containsEntry("ACTION_PATH", "${{ github.action_path }}");
    assertThat(Path.of(".github/actions/pack-build/use-classic-image-store.sh")).isExecutable();
  }

  @Test
  @DisplayName("Should rebuild package images when Maven or wrapper inputs change")
  void shouldRebuildPackageImagesWhenMavenOrWrapperInputsChange() throws IOException {
    var workflow = yaml(".github/workflows/ci.yml");
    var changes = map(map(workflow.get("jobs")).get("changes"));
    var filterStep = stepNamed(listOfMaps(changes.get("steps")), "Filter changed paths");
    var filters = (String) map(filterStep.get("with")).get("filters");

    assertThat(filters)
        .contains(
            "- 'pom.xml'",
            "- 'mvnw'",
            "- 'mvnw.cmd'",
            "- '.mvn/**'",
            "- 'Procfile'",
            "- 'src/main/java/com/streamarr/server/services/authorization/cedar/**'");
  }

  @Test
  @DisplayName("Should avoid a Node runtime dependency when packaging the server image")
  void shouldAvoidNodeRuntimeDependencyWhenPackagingServerImage() {
    assertThat(Path.of(".nvmrc")).doesNotExist();
    assertThat(Path.of(".node-version")).doesNotExist();
  }

  @Test
  @DisplayName("Should exclude media executables when packaging the server image")
  void shouldExcludeMediaExecutablesWhenPackagingServerImage() throws IOException {
    var action = yaml(".github/actions/pack-build/action.yml");
    var buildStep =
        stepNamed(listOfMaps(map(action.get("runs")).get("steps")), "Build with pack CLI");
    var buildCommand = (String) buildStep.get("run");

    assertThat(buildCommand)
        .doesNotContain("buildpacks/ffmpeg")
        .contains("${ACTION_PATH}/verify-server-image.sh");
    assertThat(Path.of("buildpacks/ffmpeg/buildpack.toml")).doesNotExist();
    assertThat(Path.of("buildpacks/ffmpeg/bin/build")).doesNotExist();
  }

  @Test
  @DisplayName("Should grant only read access to release jobs that need GitHub metadata")
  void shouldGrantOnlyReadAccessToReleaseJobsThatNeedGitHubMetadata() throws IOException {
    var workflow = yaml(".github/workflows/publish-release.yml");
    var jobs = map(workflow.get("jobs"));
    var buildReleaseImages = map(jobs.get("build_release_images"));
    var publishRelease = map(jobs.get("publish_release"));
    var validateRelease = map(jobs.get("validate_release"));

    assertThat(map(workflow.get("permissions"))).isEmpty();
    assertThat(map(buildReleaseImages.get("permissions"))).isEqualTo(Map.of("contents", "read"));
    assertThat(map(validateRelease.get("permissions"))).isEqualTo(Map.of("contents", "read"));
    assertThat(map(publishRelease.get("permissions"))).isEqualTo(Map.of("contents", "read"));
  }

  @Test
  @DisplayName("Should derive OCI revision from checked out source when packaging an image")
  void shouldDeriveOciRevisionFromCheckedOutSourceWhenPackagingAnImage() throws IOException {
    var action = yaml(".github/actions/pack-build/action.yml");
    var buildStep =
        stepNamed(listOfMaps(map(action.get("runs")).get("steps")), "Build with pack CLI");
    var buildCommand = (String) buildStep.get("run");
    var releaseWorkflow = yaml(".github/workflows/publish-release.yml");
    var releaseBuild = map(map(releaseWorkflow.get("jobs")).get("build_release_images"));
    var releasePackStep =
        listOfMaps(releaseBuild.get("steps")).stream()
            .filter(step -> "$/.github/actions/pack-build".equals(step.get("uses")))
            .findFirst()
            .orElseThrow();

    assertThat(map(action.get("inputs"))).containsKey("image-version");
    assertThat(buildCommand)
        .contains(
            "image_revision=\"$(git rev-parse HEAD)\"",
            "BP_OCI_SOURCE=${GITHUB_SERVER_URL}/${GITHUB_REPOSITORY}",
            "BP_OCI_REVISION=${image_revision}",
            "BP_OCI_VERSION=${INPUT_IMAGE_VERSION}",
            "\"${image_revision}\"")
        .doesNotContain("BP_OCI_REVISION=${GITHUB_SHA}");
    assertThat(map(releasePackStep.get("with")))
        .containsEntry("image-version", "${{ needs.validate_release.outputs.version }}");
  }

  @Test
  @DisplayName("Should build and verify every supported architecture when a pull request changes")
  void shouldBuildAndVerifyEverySupportedArchitectureWhenAPullRequestChanges() throws IOException {
    var workflow = yaml(".github/workflows/ci.yml");
    var jobs = map(workflow.get("jobs"));

    assertThat(jobs).containsKey("package_image");

    var packageImage = map(jobs.get("package_image"));
    var strategy = map(packageImage.get("strategy"));
    var matrix = map(strategy.get("matrix"));
    var architectures = listOfMaps(matrix.get("include"));
    var steps = listOfMaps(packageImage.get("steps"));
    var packStep =
        steps.stream()
            .filter(step -> "$/.github/actions/pack-build".equals(step.get("uses")))
            .findFirst()
            .orElseThrow();

    assertThat(packageImage).containsEntry("runs-on", "${{ matrix.runner }}");
    assertThat(architectures)
        .containsExactlyInAnyOrder(
            Map.of("architecture", "amd64", "runner", "ubuntu-26.04"),
            Map.of("architecture", "arm64", "runner", "ubuntu-26.04-arm"));
    assertThat(map(packStep.get("with")))
        .containsEntry("image-version", "${{ needs.changes.outputs.version }}");
    assertThat(steps.stream().map(step -> step.get("name")).toList())
        .containsSubsequence(
            "Build and verify package image",
            "Run HLS smoke tests",
            "Login to Docker Hub",
            "Publish verified native image",
            "Upload verified native image");
    assertThat(map(stepNamed(steps, "Publish verified native image").get("with")))
        .containsEntry("image", "${{ steps.package.outputs.image }}")
        .containsEntry("architecture", "${{ matrix.architecture }}");
  }

  @ParameterizedTest
  @CsvSource({
    "push, refs/heads/main, true",
    "push, refs/heads/feature, false",
    "pull_request, refs/pull/389/merge, false",
    "pull_request, refs/heads/main, false",
    "workflow_dispatch, refs/heads/main, false"
  })
  @DisplayName("Should publish verified native images only when building a reviewed main push")
  void shouldPublishVerifiedNativeImagesOnlyWhenBuildingReviewedMainPush(
      String event, String ref, boolean publish) throws Exception {
    var workflow = yaml(".github/workflows/ci.yml");
    var packageImage = map(map(workflow.get("jobs")).get("package_image"));
    var publishStep =
        stepNamed(listOfMaps(packageImage.get("steps")), "Publish verified native image");
    var expression =
        publishStep
            .get("if")
            .toString()
            .replace("${{", "")
            .replace("}}", "")
            .replace("github.event_name", "'" + event + "'")
            .replace("github.ref", "'" + ref + "'");

    var process = new ProcessBuilder("bash", "-c", "[[ " + expression + " ]]").start();

    assertThat(process.waitFor(10, TimeUnit.SECONDS))
        .as("Publication condition completed")
        .isTrue();
    assertThat(process.exitValue()).isEqualTo(publish ? 0 : 1);
  }

  @Test
  @DisplayName("Should not ship an Apt manifest when packaging without the Apt buildpack")
  void shouldNotShipAnAptManifestWhenPackagingWithoutTheAptBuildpack() throws IOException {
    var buildAction = Files.readString(Path.of(".github/actions/pack-build/action.yml"));

    assertThat(buildAction).doesNotContain("paketo-buildpacks/apt");
    assertThat(Path.of("apt.yml")).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should pin and track independently versioned Pack inputs when packaging container images")
  void shouldPinAndTrackIndependentlyVersionedPackInputsWhenPackagingContainerImages()
      throws IOException {
    var buildAction = Files.readString(Path.of(".github/actions/pack-build/action.yml"));
    var renovateConfig = new ObjectMapper().readTree(Files.readString(Path.of("renovate.json")));
    var dependencyPattern =
        Pattern.compile(
            "--(?:builder|buildpack) (?<depName>[^\\s\\\\]+?)(?:[:@])"
                + "(?<currentValue>\\d+\\.\\d+\\.\\d+)");
    var pinnedDependencies = dependencyPins(dependencyPattern, buildAction);
    var trackedDependencies =
        StreamSupport.stream(renovateConfig.path("customManagers").spliterator(), false)
            .filter(manager -> managesFile(manager, ".github/actions/pack-build/action.yml"))
            .flatMap(manager -> dependencyPins(manager, buildAction).stream())
            .collect(Collectors.toSet());

    assertThat(pinnedDependencies)
        .as("every independently pinned Pack input must be extractable by Renovate")
        .isNotEmpty()
        .isEqualTo(trackedDependencies);
  }

  @Test
  @DisplayName("Should build every supported architecture when publishing a release")
  void shouldBuildEverySupportedArchitectureWhenPublishingARelease() throws IOException {
    var workflow = yaml(".github/workflows/publish-release.yml");
    var buildReleaseImages = map(map(workflow.get("jobs")).get("build_release_images"));
    var matrix = map(map(buildReleaseImages.get("strategy")).get("matrix"));
    var architectures = listOfMaps(matrix.get("include"));
    var buildStep =
        listOfMaps(buildReleaseImages.get("steps")).stream()
            .filter(step -> "$/.github/actions/pack-build".equals(step.get("uses")))
            .findFirst()
            .orElseThrow();

    assertThat(buildReleaseImages).containsEntry("runs-on", "${{ matrix.runner }}");
    assertThat(architectures)
        .containsExactlyInAnyOrder(
            Map.of("architecture", "amd64", "runner", "ubuntu-26.04"),
            Map.of("architecture", "arm64", "runner", "ubuntu-26.04-arm"));
    assertThat(map(buildStep.get("with")))
        .containsEntry("image-version", "${{ needs.validate_release.outputs.version }}");
    var setup = stepNamed(listOfMaps(buildReleaseImages.get("steps")), "Set up JDK 25");
    assertThat(setup.get("uses").toString())
        .matches("streamarr/streamarr-workflows/.github/actions/setup-maven@[a-f0-9]{40}");
    assertThat(setup).doesNotContainKey("with");
    assertThat(
            listOfMaps(buildReleaseImages.get("steps")).stream()
                .map(step -> step.get("name"))
                .toList())
        .containsSubsequence(
            "Set up JDK 25",
            "Build and verify package image",
            "Login to Docker Hub",
            "Publish verified native image",
            "Upload verified native image");
  }

  private static Map<String, Object> yaml(String file) throws IOException {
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

  private static Map<String, Object> stepNamed(
      List<Map<String, Object>> steps, String expectedName) {
    return steps.stream()
        .filter(step -> expectedName.equals(step.get("name")))
        .findFirst()
        .orElseThrow();
  }

  private static Set<String> dependencyPins(Pattern pattern, String content) {
    var pins = new HashSet<String>();
    var matcher = pattern.matcher(content);
    while (matcher.find()) {
      pins.add(matcher.group("depName") + "@" + matcher.group("currentValue"));
    }
    return pins;
  }

  private static Set<String> dependencyPins(JsonNode manager, String content) {
    return StreamSupport.stream(manager.path("matchStrings").spliterator(), false)
        .flatMap(node -> dependencyPins(Pattern.compile(node.asString()), content).stream())
        .collect(Collectors.toSet());
  }

  private static boolean managesFile(JsonNode manager, String file) {
    return StreamSupport.stream(manager.path("managerFilePatterns").spliterator(), false)
        .map(JsonNode::asString)
        .map(PackagedConfigurationTest::patternBetweenSlashes)
        .anyMatch(pattern -> pattern.matcher(file).matches());
  }

  private static Pattern patternBetweenSlashes(String renovatePattern) {
    var lastSlash = renovatePattern.lastIndexOf('/');
    return Pattern.compile(renovatePattern.substring(1, lastSlash));
  }
}
