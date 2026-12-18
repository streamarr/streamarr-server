package com.streamarr.server.fixtures;

import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import io.nats.client.Connection;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import org.testcontainers.containers.Network;
import org.testcontainers.toxiproxy.ToxiproxyContainer;

/** A NATS server of the test's own that the client under test reaches only through a proxy. */
public final class ProxiedNatsServer implements AutoCloseable {

  private static final String PROXY_IMAGE = "ghcr.io/shopify/toxiproxy:2.12.0";
  private static final int PROXY_PORT = 8666;
  private static final Duration HOLD = Duration.ofMinutes(1);

  private final Network network = Network.newNetwork();
  private final NatsServerContainer server =
      NatsServerContainer.dedicated().withNetwork(network).withNetworkAliases("nats");
  private final ToxiproxyContainer toxiproxy =
      new ToxiproxyContainer(PROXY_IMAGE).withNetwork(network);
  private final Proxy proxy;

  private ProxiedNatsServer() {
    server.start();
    toxiproxy.start();
    proxy =
        unchecked(
            () ->
                new ToxiproxyClient(toxiproxy.getHost(), toxiproxy.getControlPort())
                    .createProxy("nats", "0.0.0.0:" + PROXY_PORT, "nats:4222"));
  }

  public static ProxiedNatsServer start() {
    return new ProxiedNatsServer();
  }

  /** The server itself, which other processes reach directly. */
  public NatsServerContainer server() {
    return server;
  }

  public String url() {
    return "nats://" + toxiproxy.getHost() + ":" + toxiproxy.getMappedPort(PROXY_PORT);
  }

  /** A client of the test's own that reaches the server through the proxy, as the instance does. */
  public Connection connect() {
    return NatsServerContainer.connect(url());
  }

  /**
   * Stops the server's container and starts it again. The server's own mapped ports may change, so
   * clients reach it through the proxy afterwards.
   */
  public void restartServer() {
    var docker = server.getDockerClient();
    docker.stopContainerCmd(server.getContainerId()).exec();
    docker.startContainerCmd(server.getContainerId()).exec();
  }

  /** Closes every connection through the proxy and refuses new ones. */
  public void cut() {
    unchecked(
        () -> {
          proxy.disable();
          return proxy;
        });
  }

  public void restore() {
    unchecked(
        () -> {
          proxy.enable();
          return proxy;
        });
  }

  /** Delays everything the server sends through the proxy until {@link #release()} forwards it. */
  public void holdServerReplies() {
    unchecked(() -> proxy.toxics().latency("hold", ToxicDirection.DOWNSTREAM, HOLD.toMillis()));
  }

  /** Resets each connection through the proxy once it reaches the server, until released. */
  public void resetEachConnection() {
    unchecked(() -> proxy.toxics().resetPeer("reset", ToxicDirection.DOWNSTREAM, 0));
  }

  public void release() {
    unchecked(
        () -> {
          for (var toxic : proxy.toxics().getAll()) {
            toxic.remove();
          }

          return proxy;
        });
  }

  @Override
  public void close() {
    toxiproxy.stop();
    server.stop();
    network.close();
  }

  private static <T> T unchecked(ProxyCall<T> call) {
    try {
      return call.run();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @FunctionalInterface
  private interface ProxyCall<T> {
    T run() throws IOException;
  }
}
