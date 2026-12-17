package com.streamarr.server.fixtures;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.streamarr.server.config.observability.ComposeFile;
import io.nats.client.Connection;
import io.nats.client.Nats;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/** A NATS server that runs the image {@code docker-compose.yml} pins. */
public final class NatsServerContainer extends GenericContainer<NatsServerContainer> {

  private static final int CLIENT_PORT = 4222;
  private static final NatsServerContainer SHARED = new NatsServerContainer();

  private NatsServerContainer() {
    super(ComposeFile.service("nats").path("image").asString());
    withExposedPorts(CLIENT_PORT);
    waitingFor(Wait.forLogMessage(".*Server is ready.*", 1));
  }

  /** The one server that the test classes share, started on first use. */
  public static synchronized NatsServerContainer shared() {
    if (!SHARED.isRunning()) {
      SHARED.start();
    }

    return SHARED;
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
                            Ports.Binding.bindPort(hostPort), ExposedPort.tcp(CLIENT_PORT))));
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
}
