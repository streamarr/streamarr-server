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
import java.util.concurrent.CopyOnWriteArrayList;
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
  private final List<Runnable> reconnectActions = new CopyOnWriteArrayList<>();
  private final AtomicReference<Attempt> current = new AtomicReference<>();
  private Connection subscribedConnection;

  public NatsMessaging(@NonNull NatsProperties properties) {
    this.url = properties.url();
  }

  public <T extends Message> void publish(@NonNull NatsSubject<T> subject, @NonNull T message) {
    var connected = Optional.ofNullable(current.get()).map(Attempt::connection);
    if (connected.isEmpty()) {
      return;
    }

    // The client refuses a message above the server's payload limit, and playback never waits on
    // NATS, so the message is dropped like one that a lost connection drops.
    try {
      connected.get().publish(subject.name(), message.toByteArray());
    } catch (IllegalStateException | IllegalArgumentException e) {
      log.warn("Could not publish a message to {}.", subject, e);
    }
  }

  /**
   * Hands every message on the subject to the receiver, on a thread of the subject's own, from the
   * next start on. Receivers register before NATS messaging starts.
   */
  public synchronized <T extends Message> void subscribe(
      @NonNull NatsSubject<T> subject, @NonNull Consumer<T> receiver) {
    receivers.add(new Receiver<>(subject, receiver));
  }

  /**
   * Runs the action after each reconnect, once the receivers subscribe again, because this instance
   * may have missed messages meanwhile. A first connection after a failed attempt is a reconnect.
   */
  public void whenReconnected(@NonNull Runnable action) {
    reconnectActions.add(action);
  }

  @Override
  public void start() {
    var attempt = new Attempt();
    if (!current.compareAndSet(null, attempt)) {
      return;
    }

    try {
      Nats.connectAsynchronously(connectionOptions(attempt), true);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while starting to connect to NATS.", e);
    }
  }

  // Without a limit, the client keeps reconnecting through an outage of any length. A publish
  // during the outage drops its message once the client's queue is full instead of waiting.
  Options connectionOptions(ConnectionListener listener) {
    return new Options.Builder()
        .server(url)
        .maxReconnects(-1)
        .discardMessagesWhenOutgoingQueueFull()
        .connectionListener(listener)
        .build();
  }

  @Override
  public void stop() {
    var stopping = current.getAndSet(null);
    if (stopping != null) {
      close(stopping.connection());
    }
  }

  @Override
  public boolean isRunning() {
    return current.get() != null;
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

  // The client hands over a start's connection only through its listener, possibly after a stop or
  // a later start; a connection whose start is no longer current closes.
  private final class Attempt implements ConnectionListener {

    private final AtomicReference<Connection> connection = new AtomicReference<>();

    @Override
    public void connectionEvent(Connection eventConnection, Events event) {
      connection.set(eventConnection);
      if (current.get() != this) {
        close(eventConnection);
        return;
      }

      log.info("NATS connection event: {}.", event);
      if (event == Events.CONNECTED || event == Events.RECONNECTED) {
        openSubscriptions(eventConnection);
      }

      // The client reports RESUBSCRIBED last in each reconnect, after it subscribes again, and one
      // thread runs its callbacks in order, so receivers that RECONNECTED opened are open too.
      if (event == Events.RESUBSCRIBED) {
        reconnectActions.forEach(Runnable::run);
      }
    }

    private Connection connection() {
      return connection.get();
    }

    // The client subscribes again by itself after a reconnect; a start after stop opens a new
    // connection. Checks the current attempt under subscribe's lock, so a stale attempt never
    // replaces the connection a later attempt opened its receivers on.
    private void openSubscriptions(Connection connected) {
      synchronized (NatsMessaging.this) {
        if (current.get() != this || connected == subscribedConnection) {
          return;
        }

        subscribedConnection = connected;
        receivers.forEach(receiver -> receiver.open(connected));
      }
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
