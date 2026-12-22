package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@DisplayName("Renovate Configuration Tests")
class RenovateConfigurationTest {

  private static final String SHARED_WORKFLOWS = "streamarr/streamarr-workflows";
  // Renovate reads the ref after the commit pin from its comment, then follows that branch's head.
  private static final Pattern TRACKED_SHARED_WORKFLOW =
      Pattern.compile("\\s*(?:- )?uses: " + SHARED_WORKFLOWS + "/\\S+@[a-f0-9]{40} # main");
  private static final Pattern VERSION_PROPERTY =
      Pattern.compile("<(?<name>[\\w.-]+\\.version)>[^<]*</\\k<name>>");
  // The form that customManagers:mavenPropertyVersions, enabled by the shared preset, reads.
  private static final Pattern ANNOTATED_VERSION_PROPERTY =
      Pattern.compile(
          "<!-- renovate: depName=[^\\s:]+:[^\\s:]+ -->\\s+<(?<name>[\\w.-]+\\.version)>[^<]+</");
  private static final Pattern PROPERTY_REFERENCE = Pattern.compile("\\$\\{(?<name>[^}]+)}");
  // Renovate's Maven manager reads a <version> only inside these elements.
  private static final Set<String> COORDINATES =
      Set.of("dependency", "plugin", "extension", "parent", "path");

  @Test
  @DisplayName("Should follow the shared Streamarr policy when Renovate proposes updates")
  void shouldFollowTheSharedStreamarrPolicyWhenRenovateProposesUpdates() throws IOException {
    var renovate = new ObjectMapper().readTree(Files.readString(Path.of("renovate.json")));

    assertThat(renovate.path("extends").valueStream().map(JsonNode::asString).toList())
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
  @DisplayName("Should update pip requirements when the shared policy ignores test folders")
  void shouldUpdatePipRequirementsWhenTheSharedPolicyIgnoresTestFolders() throws IOException {
    var mapper = new ObjectMapper();
    var renovate = mapper.readTree(Files.readString(Path.of("renovate.json")));

    assertThat(renovate.at("/pip_requirements/ignorePaths"))
        .as("paths where Renovate ignores a pip requirements file")
        .isEqualTo(mapper.createArrayNode());
  }

  @Test
  @DisplayName("Should update a version property when no dependency in the POM references it")
  void shouldUpdateAVersionPropertyWhenNoDependencyInThePomReferencesIt() throws Exception {
    var pom = Files.readString(Path.of("pom.xml"));
    var versionReferences = versionReferencesByCoordinate();
    var inCoordinates = versionReferences.get(true);
    var outsideCoordinates = versionReferences.get(false);
    var unseen =
        VERSION_PROPERTY
            .matcher(pom)
            .results()
            .map(property -> property.group("name"))
            .filter(name ->
                !pom.contains("${" + name + "}")
                    || (outsideCoordinates.contains(name) && !inCoordinates.contains(name)))
            .toList();
    var annotated =
        ANNOTATED_VERSION_PROPERTY
            .matcher(pom)
            .results()
            .map(match -> match.group("name"))
            .toList();

    assertThat(unseen)
        .as("version properties that Renovate's Maven manager cannot see")
        .isNotEmpty();
    assertThat(annotated)
        .as("annotated properties, which a property in a dependency version must not be")
        .containsExactlyInAnyOrderElementsOf(unseen);
  }

  private static Map<Boolean, Set<String>> versionReferencesByCoordinate() throws Exception {
    var factory = DocumentBuilderFactory.newNSInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    var versions =
        factory
            .newDocumentBuilder()
            .parse(Path.of("pom.xml").toFile())
            .getElementsByTagNameNS("*", "version");

    return IntStream.range(0, versions.getLength())
        .mapToObj(versions::item)
        .collect(
            Collectors.partitioningBy(
                version -> COORDINATES.contains(version.getParentNode().getLocalName()),
                Collectors.flatMapping(
                    version ->
                        PROPERTY_REFERENCE
                            .matcher(version.getTextContent())
                            .results()
                            .map(reference -> reference.group("name")),
                    Collectors.toSet())));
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
