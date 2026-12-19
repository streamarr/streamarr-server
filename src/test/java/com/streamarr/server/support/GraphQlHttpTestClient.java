package com.streamarr.server.support;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Posts GraphQL documents to a running server over real HTTP, the way clients send them. */
public final class GraphQlHttpTestClient implements AutoCloseable {

  private static final ObjectMapper JSON = new ObjectMapper();

  private final HttpClient httpClient = HttpClient.newHttpClient();
  private final URI endpoint;

  public GraphQlHttpTestClient(URI endpoint) {
    this.endpoint = endpoint;
  }

  /** Executes one document with a bearer token and returns the JSON response body. */
  public JsonNode execute(String bearerToken, String document) {
    return post(endpoint, bearerToken, Map.of("query", document));
  }

  /** Executes one document with its variables, which may hold nulls. */
  public JsonNode execute(String bearerToken, String document, Map<String, ?> variables) {
    return post(endpoint, bearerToken, Map.of("query", document, "variables", variables));
  }

  /** Executes one playback document, which a client sends with its playback session's ID as ps. */
  public JsonNode executeForPlaybackSession(
      String bearerToken, String playbackSessionId, String document) {
    var addressed =
        UriComponentsBuilder.fromUri(endpoint).queryParam("ps", playbackSessionId).build().toUri();
    return post(addressed, bearerToken, Map.of("query", document));
  }

  private JsonNode post(URI uri, String bearerToken, Map<String, ?> body) {
    var request =
        HttpRequest.newBuilder(uri)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Authorization", "Bearer " + bearerToken)
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
            .build();
    return JSON.readTree(send(request).body());
  }

  public HttpResponse<String> send(HttpRequest request) {
    try {
      return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (IOException e) {
      throw new AssertionError("The GraphQL request failed", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while sending a GraphQL request", e);
    }
  }

  @Override
  public void close() {
    httpClient.close();
  }
}
