package com.streamarr.server.fixtures;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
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
import tools.jackson.databind.json.JsonMapper;

/** A NATS server that runs the image {@code docker-compose.yml} pins. */
public final class NatsServerContainer extends GenericContainer<NatsServerContainer> {

  private static final int CLIENT_PORT = 4222;
  private static final int MONITORING_PORT = 8222;
  private static final NatsServerContainer SHARED = new NatsServerContainer();

  private NatsServerContainer() {
    super(ComposeFile.service("nats").path("image").asString());
    withExposedPorts(CLIENT_PORT, MONITORING_PORT);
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

  /** A server that listens on the given host port once a test starts it. */
  public static NatsServerContainer onHostPort(int hostPort) {
    return new NatsServerContainer()
        .withCreateContainerCmdModifier(
            command ->
                command
                    .getHostConfig()
                    .withPortBindings(
                        new PortBinding(
                            Ports.Binding.bindPort(hostPort), ExposedPort.tcp(CLIENT_PORT)),
                        new PortBinding(Ports.Binding.empty(), ExposedPort.tcp(MONITORING_PORT))));
  }

  public String url() {
    return "nats://" + getHost() + ":" + getMappedPort(CLIENT_PORT);
  }

  /** A client of the test's own, which publishes as another process would. */
  public Connection connect() {
    try {
      return Nats.connect(url());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while connecting to NATS.", e);
    }
  }

  /** The client connections the server reports: open now, and opened since it started. */
  public ClientConnections clientConnections() {
    var varz = URI.create("http://" + getHost() + ":" + getMappedPort(MONITORING_PORT) + "/varz");
    try (var http = HttpClient.newHttpClient()) {
      var body =
          http.send(HttpRequest.newBuilder(varz).build(), HttpResponse.BodyHandlers.ofString())
              .body();
      var report = JsonMapper.builder().build().readTree(body);
      return new ClientConnections(
          report.get("connections").asInt(), report.get("total_connections").asLong());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while reading NATS monitoring.", e);
    }
  }

  public record ClientConnections(int open, long everOpened) {}
}
