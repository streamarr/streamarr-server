package com.streamarr.server.services.nats;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.streamarr.server.properties.NatsProperties;
import io.nats.client.Connection;
import io.nats.client.ConnectionListener;
import io.nats.client.Nats;
import io.nats.client.Options;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * This server instance's connection to NATS, which carries protobuf messages between processes. The
 * instance starts without NATS and connects whenever NATS becomes available. A message published
 * before the first connection attempt is lost.
 */
@Slf4j
@Component
@ConditionalOnNats
public class NatsMessaging implements SmartLifecycle {

  private final String url;
  private final List<Receiver<?>> receivers = new ArrayList<>();
  private final AtomicReference<Connection> connection = new AtomicReference<>();
  private volatile boolean running;
  private Connection subscribedConnection;

  public NatsMessaging(@NonNull NatsProperties properties) {
    this.url = properties.url();
  }

  public <T extends Message> void publish(@NonNull NatsSubject<T> subject, @NonNull T message) {
    var current = connection.get();
    if (current == null) {
      return;
    }

    try {
      current.publish(subject.name(), message.toByteArray());
    } catch (IllegalStateException e) {
      log.warn("Could not publish a message to {}.", subject, e);
    }
  }

  /** Hands every message on the subject to the receiver, on a thread of the subject's own. */
  public synchronized <T extends Message> void subscribe(
      @NonNull NatsSubject<T> subject, @NonNull Consumer<T> receiver) {
    var subscription = new Receiver<>(subject, receiver);
    receivers.add(subscription);
    if (subscribedConnection != null) {
      subscription.open(subscribedConnection);
    }
  }

  @Override
  public void start() {
    running = true;
    // Without a limit, the client keeps reconnecting through an outage of any length.
    var options =
        new Options.Builder()
            .server(url)
            .maxReconnects(-1)
            .connectionListener(this::onConnectionEvent)
            .build();
    try {
      Nats.connectAsynchronously(options, true);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while starting to connect to NATS.", e);
    }
  }

  @Override
  public void stop() {
    running = false;
    close(connection.get());
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  // The client hands over its connection only through these events, the first of which may come
  // after stop.
  private void onConnectionEvent(Connection eventConnection, ConnectionListener.Events event) {
    connection.set(eventConnection);
    if (!running) {
      close(eventConnection);
      return;
    }

    log.info("NATS connection event: {}.", event);
    if (event == ConnectionListener.Events.CONNECTED
        || event == ConnectionListener.Events.RECONNECTED) {
      openSubscriptions(eventConnection);
    }
  }

  // The client subscribes again by itself after a reconnect; a start after stop opens a new
  // connection.
  private synchronized void openSubscriptions(Connection connected) {
    if (connected == subscribedConnection) {
      return;
    }

    subscribedConnection = connected;
    receivers.forEach(receiver -> receiver.open(connected));
  }

  private static void close(Connection closing) {
    if (closing == null) {
      return;
    }

    try {
      closing.close();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private record Receiver<T extends Message>(NatsSubject<T> subject, Consumer<T> receiver) {

    private void open(Connection connected) {
      connected
          .createDispatcher(message -> parse(message.getData()).ifPresent(receiver))
          .subscribe(subject.name());
    }

    private Optional<T> parse(byte[] data) {
      try {
        return Optional.of(subject.parser().parseFrom(data));
      } catch (InvalidProtocolBufferException e) {
        log.warn("Skipped a message on {} that is not a valid message of its type.", subject, e);
        return Optional.empty();
      }
    }
  }
}
