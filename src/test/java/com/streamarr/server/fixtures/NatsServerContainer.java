package com.streamarr.server.fixtures;

import com.streamarr.server.config.observability.ComposeFile;
import io.nats.client.Connection;
import io.nats.client.Nats;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A NATS server with JetStream that runs the image {@code docker-compose.yml} pins. */
public final class NatsServerContainer extends GenericContainer<NatsServerContainer> {

  private static final int CLIENT_PORT = 4222;
  private static final int MONITORING_PORT = 8222;
  private static final NatsServerContainer SHARED = new NatsServerContainer();

  private NatsServerContainer() {
    super(ComposeFile.image("nats"));
    withExposedPorts(CLIENT_PORT, MONITORING_PORT);
    withCommand("--jetstream", "--http_port", String.valueOf(MONITORING_PORT));
    waitingFor(Wait.forLogMessage(".*Server is ready.*", 1));
  }

  /** The one server that the test classes share, started on first use. */
  public static synchronized NatsServerContainer shared() {
    if (!SHARED.isRunning()) {
      SHARED.start();
    }

    return SHARED;
  }

  /** A server of the test's own, which no other test connects to. */
  public static NatsServerContainer dedicated() {
    return new NatsServerContainer();
  }

  public String url() {
    return "nats://" + getHost() + ":" + getMappedPort(CLIENT_PORT);
  }

  /** A client of the test's own, which publishes as another process would. */
  public Connection connect() {
    return connect(url());
  }

  static Connection connect(String url) {
    try {
      return Nats.connect(url);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while connecting to NATS.", e);
    }
  }

  /** The client connections the server reports: open now, and opened since it started. */
  public ClientConnections clientConnections() {
    var report = monitoring("varz");
    return new ClientConnections(
        report.get("connections").asInt(), report.get("total_connections").asLong());
  }

  /** The subscriptions that the server's open client connections hold. */
  public int clientSubscriptions() {
    var subscriptions = 0;
    for (var connection : monitoring("connz").get("connections")) {
      subscriptions += connection.get("subscriptions").asInt();
    }

    return subscriptions;
  }

  /** The subscriptions on one subject that the server's open client connections hold. */
  public long subscriptionsOn(String subject) {
    return monitoring("connz?subs=1")
        .get("connections")
        .valueStream()
        .flatMap(connection -> connection.path("subscriptions_list").valueStream())
        .filter(subscribed -> subject.equals(subscribed.asString()))
        .count();
  }

  private JsonNode monitoring(String endpoint) {
    var uri =
        URI.create("http://" + getHost() + ":" + getMappedPort(MONITORING_PORT) + "/" + endpoint);
    try (var http = HttpClient.newHttpClient()) {
      var body =
          http.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString())
              .body();
      return JsonMapper.builder().build().readTree(body);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while reading NATS monitoring.", e);
    }
  }

  public record ClientConnections(int open, long everOpened) {}
}
