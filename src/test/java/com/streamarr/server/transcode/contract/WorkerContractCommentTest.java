package com.streamarr.server.transcode.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Worker Contract Comment Tests")
class WorkerContractCommentTest {

  private static final Path PROTO_ROOT = Path.of("src/main/protobuf");

  // A string literal matches first, so that a "//" or "/*" inside one is not read as a comment.
  private static final Pattern STRING_LITERAL_OR_COMMENT =
      Pattern.compile(
          "\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])*'|//[^\\n]*|/\\*.*?(?:\\*/|\\z)",
          Pattern.DOTALL);

  @Test
  @DisplayName("Should carry no comment in any proto file when publishing the worker protocol")
  void shouldCarryNoCommentInAnyProtoFileWhenPublishingWorkerProtocol() throws IOException {
    assertThat(protoFiles())
        .isNotEmpty()
        .allSatisfy(protoFile -> assertThat(commentsIn(protoFile)).isEmpty());
  }

  private static List<Path> protoFiles() throws IOException {
    try (var paths = Files.walk(PROTO_ROOT)) {
      return paths.filter(path -> path.toString().endsWith(".proto")).toList();
    }
  }

  private static List<String> commentsIn(Path protoFile) throws IOException {
    var text = Files.readString(protoFile);

    return STRING_LITERAL_OR_COMMENT
        .matcher(text)
        .results()
        .filter(token -> token.group().startsWith("/"))
        .map(comment -> "line " + lineOf(text, comment.start()) + ": " + comment.group())
        .toList();
  }

  private static long lineOf(String text, int offset) {
    return text.substring(0, offset).chars().filter(character -> character == '\n').count() + 1;
  }
}
