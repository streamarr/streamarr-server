package com.streamarr.server.config;

import static com.streamarr.server.support.ProcessTestSupport.awaitCompletion;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.yaml.snakeyaml.Yaml;

@Tag("UnitTest")
@DisplayName("Buf Publication Workflow Tests")
class BufPublicationWorkflowTest {

  @Test
  @DisplayName(
      "Should verify published stubs and retain their immutable pin when the module is published")
  void shouldVerifyPublishedStubsAndRetainTheirImmutablePinWhenTheModuleIsPublished()
      throws Exception {
    var steps = publishSteps();
    var publication = pushStep(steps);
    var verification = stepRunning(steps, "verify-buf-consumer.sh");
    var artifact = stepUsing(steps, "actions/upload-artifact@");

    assertThat(steps.indexOf(verification)).isGreaterThan(steps.indexOf(publication));
    assertThat(steps.indexOf(artifact)).isGreaterThan(steps.indexOf(verification));
    assertThat(map(artifact.get("with")))
        .containsEntry("name", "contracts-pin-${{ github.sha }}")
        .containsEntry("path", "target/buf-consumer-pin.properties");
    assertThat(map(workflow().get("permissions"))).containsExactly(Map.entry("contents", "read"));
  }

  @Test
  @DisplayName("Should push to the existing module without creating one when publishing")
  void shouldPushToTheExistingModuleWithoutCreatingOneWhenPublishing() throws Exception {
    var publication = pushStep(publishSteps());

    assertThat(map(publication.get("with"))).containsEntry("push_disable_create", true);
  }

  @Test
  @DisplayName("Should fail the job when the contract fails its lint or format check")
  void shouldFailTheJobWhenTheContractFailsItsLintOrFormatCheck() throws Exception {
    var steps = publishSteps();
    var check = checkStep(steps);
    var push = pushStep(steps);

    assertThat(map(check.get("with"))).containsEntry("lint", true).containsEntry("format", true);
    assertThat(check.getOrDefault("continue-on-error", false)).isEqualTo(false);
    assertThat(steps.indexOf(check)).isLessThan(steps.indexOf(push));
    assertThat(map(push.get("with"))).containsEntry("lint", false).containsEntry("format", false);
  }

  @ParameterizedTest
  @CsvSource({"success, false", "failure, true"})
  @DisplayName("Should ask the remote where main points only when the push fails")
  void shouldAskTheRemoteWhereMainPointsOnlyWhenThePushFails(String pushOutcome, boolean expected)
      throws Exception {
    var steps = publishSteps();
    var mainCheck = stepRunning(steps, "require-main-moved.sh");

    assertThat(steps.indexOf(mainCheck)).isGreaterThan(steps.indexOf(pushStep(steps)));
    assertThat(runsAfterPush(mainCheck, pushOutcome))
        .as("main check runs after a push with outcome %s", pushOutcome)
        .isEqualTo(expected);
  }

  @ParameterizedTest
  @CsvSource({"success, true", "failure, false"})
  @DisplayName("Should verify and pin the published module only when the push succeeds")
  void shouldVerifyAndPinThePublishedModuleOnlyWhenThePushSucceeds(
      String pushOutcome, boolean expected) throws Exception {
    var steps = publishSteps();

    assertThat(runsAfterPush(stepRunning(steps, "verify-buf-consumer.sh"), pushOutcome))
        .as("consumer verification runs after a push with outcome %s", pushOutcome)
        .isEqualTo(expected);
    assertThat(runsAfterPush(stepUsing(steps, "actions/upload-artifact@"), pushOutcome))
        .as("pin upload runs after a push with outcome %s", pushOutcome)
        .isEqualTo(expected);
  }

  @Test
  @DisplayName("Should use the contracts Java SDK when the consumer builds independently")
  void shouldUseTheContractsJavaSdkWhenTheConsumerBuildsIndependently() throws Exception {
    var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    var project =
        factory.newDocumentBuilder().parse(Path.of(".github/buf-consumer/pom.xml").toFile());
    var xpath = XPathFactory.newInstance().newXPath();

    assertThat(xpath.evaluate("/project/parent", project)).isEmpty();
    assertThat(xpath.evaluate("count(/project/dependencies/dependency)", project)).isEqualTo("1");
    assertThat(xpath.evaluate("/project/dependencies/dependency/groupId", project))
        .isEqualTo("build.buf.gen");
    assertThat(xpath.evaluate("/project/dependencies/dependency/artifactId", project))
        .isEqualTo("streamarr-org_contracts_grpc_java");
    assertThat(xpath.evaluate("/project/dependencies/dependency/version", project))
        .isEqualTo("${buf.sdk.version}");
    assertThat(xpath.evaluate("/project/repositories/repository/url", project))
        .isEqualTo("https://buf.build/gen/maven");
    try (var files = Files.walk(Path.of(".github/buf-consumer"))) {
      assertThat(files.filter(path -> path.toString().endsWith(".proto")).toList()).isEmpty();
    }
  }

  @Test
  @DisplayName("Should declare only the contracts module when configuring Buf")
  void shouldDeclareOnlyTheContractsModuleWhenConfiguringBuf() throws Exception {
    try (var input = Files.newInputStream(Path.of("buf.yaml"))) {
      Map<String, Object> module = new Yaml().load(input);

      assertThat(module)
          .containsEntry(
              "modules",
              List.of(
                  Map.of(
                      "path", "src/main/protobuf", "name", "buf.build/streamarr-org/contracts")));
    }
  }

  @Test
  @DisplayName(
      "Should apply buf's WIRE_JSON rules except FIELD_SAME_ONEOF when comparing the Protobuf"
          + " contract with its base")
  void shouldApplyBufsWireJsonRulesExceptFieldSameOneofWhenComparingTheProtobufContractWithItsBase()
      throws Exception {
    try (var input = Files.newInputStream(Path.of("buf.yaml"))) {
      Map<String, Object> module = new Yaml().load(input);

      assertThat(module)
          .containsEntry(
              "breaking",
              Map.of("use", List.of("WIRE_JSON"), "except", List.of("FIELD_SAME_ONEOF")));
    }
  }

  @ParameterizedTest
  @CsvSource({
    "push, refs/heads/main, true",
    "push, refs/heads/feature, false",
    "pull_request, refs/heads/main, false",
    "pull_request, refs/pull/350/merge, false",
    "workflow_dispatch, refs/heads/main, false"
  })
  @DisplayName("Should publish only when the server receives a main push")
  void shouldPublishOnlyWhenTheServerReceivesAMainPush(String event, String ref, boolean expected)
      throws Exception {
    var workflow = workflow();
    var trigger = map(workflow.get("on"));
    assertThat(trigger).containsOnlyKeys("push");
    assertThat(map(trigger.get("push"))).containsOnlyKeys("branches");
    assertThat(map(trigger.get("push"))).containsEntry("branches", List.of("main"));
    var job = map(map(workflow.get("jobs")).get("publish"));
    var condition =
        job.get("if")
            .toString()
            .replace("github.event_name", "'" + event + "'")
            .replace("github.ref", "'" + ref + "'")
            .replace("github.repository", "'streamarr/streamarr-server'");

    var process = new ProcessBuilder("bash", "-c", "[[ " + condition + " ]]").start();

    awaitCompletion(process, Duration.ofSeconds(5), "publication guard completed");
    assertThat(process.exitValue()).isEqualTo(expected ? 0 : 1);
  }

  private Map<String, Object> workflow() throws Exception {
    try (var input = Files.newInputStream(Path.of(".github/workflows/buf-publish.yml"))) {
      return new Yaml().load(input);
    }
  }

  private List<Map<String, Object>> publishSteps() throws Exception {
    var job = map(map(workflow().get("jobs")).get("publish"));
    return ((List<?>) job.get("steps")).stream().map(BufPublicationWorkflowTest::map).toList();
  }

  // GitHub adds success() to a condition without a status check, and a failed step leaves
  // success() true only when it continues on error.
  private boolean runsAfterPush(Map<String, Object> step, String pushOutcome) throws Exception {
    var push = pushStep(publishSteps());
    if (pushOutcome.equals("failure") && !Boolean.TRUE.equals(push.get("continue-on-error"))) {
      return false;
    }

    var condition =
        step.getOrDefault("if", "true")
            .toString()
            .replace("steps." + push.get("id") + ".outcome", "'" + pushOutcome + "'");
    var process = new ProcessBuilder("bash", "-c", "[[ " + condition + " ]]").start();
    awaitCompletion(process, Duration.ofSeconds(5), "step condition evaluated");
    assertThat(process.exitValue()).as(condition).isIn(0, 1);
    return process.exitValue() == 0;
  }

  private static Map<String, Object> checkStep(List<Map<String, Object>> steps) {
    return bufActionPushing(steps, false);
  }

  private static Map<String, Object> pushStep(List<Map<String, Object>> steps) {
    return bufActionPushing(steps, true);
  }

  private static Map<String, Object> bufActionPushing(
      List<Map<String, Object>> steps, boolean pushes) {
    return steps.stream()
        .filter(step -> step.getOrDefault("uses", "").toString().startsWith("bufbuild/buf-action@"))
        .filter(step -> Boolean.valueOf(pushes).equals(map(step.get("with")).get("push")))
        .findFirst()
        .orElseThrow(() -> new AssertionError("No buf-action step sets push: " + pushes));
  }

  private static Map<String, Object> stepRunning(List<Map<String, Object>> steps, String script) {
    return steps.stream()
        .filter(step -> step.getOrDefault("run", "").toString().contains(script))
        .findFirst()
        .orElseThrow();
  }

  private static Map<String, Object> stepUsing(List<Map<String, Object>> steps, String action) {
    return steps.stream()
        .filter(step -> step.getOrDefault("uses", "").toString().startsWith(action))
        .findFirst()
        .orElseThrow();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value) {
    if (value == null) {
      return Map.of();
    }

    return (Map<String, Object>) value;
  }
}
