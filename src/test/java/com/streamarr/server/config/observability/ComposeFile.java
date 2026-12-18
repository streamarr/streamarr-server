package com.streamarr.server.config.observability;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public final class ComposeFile {

  private static final Pattern VARIABLE_WITH_DEFAULT = Pattern.compile("\\$\\{([^:}]+):-([^}]*)}");
  private static final Pattern VARIABLE_WITH_ALTERNATIVE =
      Pattern.compile("\\$\\{([^:}]+):\\+((?:[^{}$]|\\$\\{[^}]*})*)}");
  private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^:}]+)}");

  private ComposeFile() {}

  public static String withDefaults(String value) {
    return withVariables(value, Map.of());
  }

  // Compose resolves ${VARIABLE:-default} to the default while the variable is unset or empty, and
  // ${VARIABLE:+alternative} to the alternative only while the variable is set and not empty.
  public static String withVariables(String value, Map<String, String> variables) {
    var withAlternatives =
        replace(
            VARIABLE_WITH_ALTERNATIVE,
            value,
            reference ->
                assigned(variables, reference).isEmpty()
                    ? ""
                    : withVariables(reference.group(2), variables));
    var withDefaults =
        replace(
            VARIABLE_WITH_DEFAULT,
            withAlternatives,
            reference -> {
              var assigned = assigned(variables, reference);
              return assigned.isEmpty() ? reference.group(2) : assigned;
            });
    return replace(VARIABLE, withDefaults, reference -> assigned(variables, reference));
  }

  private static String replace(
      Pattern pattern, String value, Function<MatchResult, String> replacement) {
    return pattern
        .matcher(value)
        .replaceAll(reference -> Matcher.quoteReplacement(replacement.apply(reference)));
  }

  private static String assigned(Map<String, String> variables, MatchResult reference) {
    return variables.getOrDefault(reference.group(1), "");
  }

  public static JsonNode service(String name) {
    return read().path("services").path(name);
  }

  public static String image(String service) {
    var image = service(service).path("image").asString();
    if (image.isBlank()) {
      throw new IllegalStateException("docker-compose.yml sets no services." + service + ".image");
    }

    return image;
  }

  public static JsonNode volumes() {
    return read().path("volumes");
  }

  private static JsonNode read() {
    try {
      return new ObjectMapper()
          .valueToTree(new Yaml().load(Files.readString(Path.of("docker-compose.yml"))));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
