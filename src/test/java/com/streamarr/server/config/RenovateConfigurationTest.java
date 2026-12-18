package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@DisplayName("Renovate Configuration Tests")
class RenovateConfigurationTest {

  private static final String SHARED_WORKFLOWS = "streamarr/streamarr-workflows";
  private static final String FORMATTER = "com.google.googlejavaformat:google-java-format";
  // Renovate reads the ref after the commit pin from its comment, then follows that branch's head.
  private static final Pattern TRACKED_SHARED_WORKFLOW =
      Pattern.compile("\\s*(?:- )?uses: " + SHARED_WORKFLOWS + "/\\S+@[a-f0-9]{40} # main");
  private static final Pattern VERSION_PROPERTY =
      Pattern.compile("<(?<name>[\\w.-]+\\.version)>[^<]*</\\k<name>>");
  // The form that customManagers:mavenPropertyVersions, enabled by the shared preset, reads.
  private static final Pattern ANNOTATED_VERSION_PROPERTY =
      Pattern.compile(
          "<!-- renovate: depName=[^\\s:]+:[^\\s:]+ -->\\s+<(?<name>[\\w.-]+\\.version)>[^<]+</");

  @Test
  @DisplayName("Should follow the shared Streamarr policy when Renovate proposes updates")
  void shouldFollowTheSharedStreamarrPolicyWhenRenovateProposesUpdates() throws IOException {
    assertThat(renovate().path("extends").valueStream().map(JsonNode::asString).toList())
        .containsExactly("github>" + SHARED_WORKFLOWS + ":renovate-preset");
  }

  @Test
  @DisplayName("Should propose each new shared workflow commit when the shared main branch moves")
  void shouldProposeEachNewSharedWorkflowCommitWhenTheSharedMainBranchMoves() throws IOException {
    var references =
        workflowLines().stream().filter(line -> line.contains(SHARED_WORKFLOWS + "/")).toList();

    assertThat(references)
        .isNotEmpty()
        .allSatisfy(line -> assertThat(line).matches(TRACKED_SHARED_WORKFLOW));
  }

  @Test
  @DisplayName("Should update a version property when no dependency in the POM references it")
  void shouldUpdateAVersionPropertyWhenNoDependencyInThePomReferencesIt() throws IOException {
    var pom = Files.readString(Path.of("pom.xml"));
    var unreferenced =
        VERSION_PROPERTY
            .matcher(pom)
            .results()
            .map(property -> property.group("name"))
            .filter(name -> !pom.contains("${" + name + "}"))
            .toList();
    var annotated =
        ANNOTATED_VERSION_PROPERTY
            .matcher(pom)
            .results()
            .map(match -> match.group("name"))
            .toList();

    assertThat(unreferenced).as("version properties no dependency references").isNotEmpty();
    assertThat(annotated)
        .as("annotated properties, which a referenced property must not be")
        .containsExactlyInAnyOrderElementsOf(unreferenced);
  }

  @Test
  @DisplayName("Should update the formatter version when Spotless pins google-java-format")
  void shouldUpdateTheFormatterVersionWhenSpotlessPinsGoogleJavaFormat() throws IOException {
    var pom = Files.readString(Path.of("pom.xml"));
    var formatterVersions =
        renovate()
            .path("customManagers")
            .valueStream()
            .filter(manager -> manager.path("depNameTemplate").asString().equals(FORMATTER))
            .flatMap(manager -> manager.path("matchStrings").valueStream())
            .flatMap(matchString -> Pattern.compile(matchString.asString()).matcher(pom).results())
            .map(match -> match.group("currentValue"))
            .toList();

    assertThat(formatterVersions).singleElement().asString().matches("\\d+(\\.\\d+)+");
  }

  private static JsonNode renovate() throws IOException {
    return new ObjectMapper().readTree(Files.readString(Path.of("renovate.json")));
  }

  private static List<String> workflowLines() throws IOException {
    var lines = new ArrayList<String>();
    try (var paths = Files.walk(Path.of(".github"))) {
      for (var file : paths.filter(path -> path.toString().matches(".*\\.ya?ml")).toList()) {
        lines.addAll(Files.readAllLines(file));
      }
    }

    return lines;
  }
}
