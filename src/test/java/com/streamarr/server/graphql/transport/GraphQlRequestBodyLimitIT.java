package com.streamarr.server.graphql.transport;

import static com.streamarr.server.support.GraphQlResults.firstErrorCode;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlHttpTestClient;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.ObjectMapper;

/**
 * A request body on /graphql may hold at most the configured limit, which AbstractIntegrationTest
 * pins. The server answers a larger body with HTTP 413 before it parses it, whether the client
 * declares the body's length or sends it in chunks.
 */
@Tag("IntegrationTest")
@DisplayName("GraphQL Request Body Limit Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GraphQlRequestBodyLimitIT extends AbstractIntegrationTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport authTestSupport;

  private AuthTestSupport.TestIdentity admin;
  private GraphQlHttpTestClient http;

  @BeforeEach
  void createAdmin() {
    admin = authTestSupport.createAdminIdentity();
    http = new GraphQlHttpTestClient(endpoint());
  }

  @AfterEach
  void releaseResources() {
    http.close();
    authTestSupport.deleteIdentity(admin);
  }

  @Test
  @DisplayName(
      "Should refuse with HTTP 413 before parsing when the declared body length exceeds the limit")
  void shouldRefuseWith413BeforeParsingWhenDeclaredBodyLengthExceedsLimit() {
    var response =
        post(BodyPublishers.ofByteArray(malformedBody(GRAPHQL_REQUEST_BODY_LIMIT_BYTES + 1)));

    assertRefused(response);
  }

  @Test
  @DisplayName("Should refuse with HTTP 413 before parsing when a chunked body exceeds the limit")
  void shouldRefuseWith413BeforeParsingWhenChunkedBodyExceedsLimit() {
    var response = post(chunked(malformedBody(GRAPHQL_REQUEST_BODY_LIMIT_BYTES + 1)));

    assertRefused(response);
  }

  @Test
  @DisplayName(
      "Should refuse with HTTP 413 when a chunked query exceeds the limit in bytes but not in"
          + " characters")
  void shouldRefuseWith413WhenChunkedQueryExceedsLimitInBytesButNotInCharacters() {
    var body = librariesQuery(GRAPHQL_REQUEST_BODY_LIMIT_BYTES + 1);
    assertThat(new String(body, StandardCharsets.UTF_8))
        .hasSizeLessThan(GRAPHQL_REQUEST_BODY_LIMIT_BYTES);

    var response = post(chunked(body));

    assertRefused(response);
  }

  @Test
  @DisplayName("Should execute a query when its declared body length equals the limit")
  void shouldExecuteQueryWhenDeclaredBodyLengthEqualsLimit() {
    var response =
        post(BodyPublishers.ofByteArray(librariesQuery(GRAPHQL_REQUEST_BODY_LIMIT_BYTES)));

    assertExecuted(response);
  }

  @Test
  @DisplayName("Should execute a query when its chunked body length equals the limit")
  void shouldExecuteQueryWhenChunkedBodyLengthEqualsLimit() {
    var response = post(chunked(librariesQuery(GRAPHQL_REQUEST_BODY_LIMIT_BYTES)));

    assertExecuted(response);
  }

  private HttpResponse<String> post(BodyPublisher body) {
    return http.send(
        HttpRequest.newBuilder(endpoint())
            .version(HttpClient.Version.HTTP_1_1)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Authorization", "Bearer " + authTestSupport.profileBearer(admin))
            .POST(body)
            .build());
  }

  private URI endpoint() {
    return URI.create("http://localhost:%d/graphql".formatted(port));
  }

  private static void assertRefused(HttpResponse<String> response) {
    assertThat(response.statusCode()).isEqualTo(413);
    assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
    assertThat(firstErrorCode(JSON.readTree(response.body()))).isEqualTo("REQUEST_TOO_LARGE");
  }

  private static void assertExecuted(HttpResponse<String> response) {
    assertThat(response.statusCode()).isEqualTo(200);
    var result = JSON.readTree(response.body());
    assertThat(result.path("errors").isMissingNode()).isTrue();
    assertThat(result.path("data").path("libraries").isArray()).isTrue();
  }

  // An unknown length makes the client send the body in chunks.
  private static BodyPublisher chunked(byte[] body) {
    return BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body));
  }

  // JSON cut off inside a string: parsing it would fail with a client error other than 413.
  private static byte[] malformedBody(int length) {
    var opening = "{\"query\":\"";
    return (opening + "#".repeat(length - opening.length())).getBytes(StandardCharsets.UTF_8);
  }

  // Valid JSON and GraphQL, padded to exactly the given bytes by a comment of two-byte
  // characters, so it holds about half as many characters as bytes.
  private static byte[] librariesQuery(int length) {
    var opening = "{\"query\":\"#";
    var closing = "\\n{ libraries { id } }\"}";
    var padding = length - opening.length() - closing.length();
    return (opening + "#".repeat(padding % 2) + "é".repeat(padding / 2) + closing)
        .getBytes(StandardCharsets.UTF_8);
  }
}
