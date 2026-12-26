package com.streamarr.server.services.nats;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import com.streamarr.server.properties.NatsProperties;
import io.nats.client.Connection;
import io.nats.client.ConnectionListener;
import io.nats.client.Dispatcher;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.MessageConsumer;
import io.nats.client.MessageHandler;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.Subscription;
import io.nats.client.api.ConsumerConfiguration;
import io.nats.client.api.RetentionPolicy;
import io.nats.client.api.StreamConfiguration;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.stereotype.Component;

/**
 * This server instance's connection to NATS, which carries protobuf messages between processes. The
 * instance starts without NATS and connects whenever NATS becomes available. A message published
 * before the first connection attempt is lost.
 */
@Slf4j
@Component
@ConditionalOnNats
public class NatsMessaging implements SmartLifecycle, ApplicationListener<ContextClosedEvent> {

  // The queue group of every request subject and the durable consumer of every work queue.
  static final String SERVER_INSTANCES = "streamarr-server";
  private static final int STREAM_NAME_IN_USE = 10058;
  private static final Duration SETUP_RETRY_DELAY = Duration.ofSeconds(5);

  private final String url;
  private final List<Registration> registrations = new ArrayList<>();
  private final Set<Listen> listens = new HashSet<>();
  private final List<Runnable> reconnectActions = new CopyOnWriteArrayList<>();
  private final AtomicReference<Attempt> current = new AtomicReference<>();
  private Connection subscribedConnection;
  private Dispatcher listenDispatcher;
  private volatile boolean closing;

  public NatsMessaging(@NonNull NatsProperties properties) {
    this.url = properties.url();
  }

  /**
   * Hands the message to the NATS client, and returns false without a connection or when the client
   * refuses it. True does not mean NATS has the message: the client can still discard it.
   */
  public <T extends Message> boolean publish(@NonNull NatsSubject<T> subject, @NonNull T message) {
    var connected = Optional.ofNullable(current.get()).map(Attempt::connection);
    if (connected.isEmpty()) {
      return false;
    }

    // The client refuses a message above the server's payload limit, and playback never waits on
    // NATS, so the message is dropped like one that a lost connection drops.
    try {
      connected.get().publish(subject.name(), message.toByteArray());
      return true;
    } catch (IllegalStateException | IllegalArgumentException e) {
      log.warn("Could not publish a message to {}.", subject, e);
      return false;
    }
  }

  /**
   * Whether NATS is connected now. The client keeps a message published during an outage and sends
   * it once NATS returns, so a message that is wrong by then asks first.
   */
  public boolean isConnected() {
    return Optional.ofNullable(current.get())
        .map(Attempt::connection)
        .filter(connection -> connection.getStatus() == Connection.Status.CONNECTED)
        .isPresent();
  }

  /**
   * Hands every message on the subject to the receiver, on a thread of the subject's own, from the
   * next start on. Receivers register before NATS messaging starts.
   */
  public synchronized <T extends Message> void subscribe(
      @NonNull NatsSubject<T> subject, @NonNull Consumer<T> receiver) {
    registrations.add(new Receiver<>(subject, receiver));
  }

  /**
   * Answers each request on the subject with the responder's reply, from the next start on. The
   * server instances share a queue group, so one of them answers each request.
   */
  public synchronized <Q extends Message, R extends Message> void respond(
      @NonNull NatsSubject.Request<Q, R> subject, @NonNull Function<Q, R> responder) {
    registrations.add(new Responder<>(subject, responder));
  }

  /**
   * Creates or updates the work queue's stream and durable consumer at each connection and hands
   * each message to the receiver. Parsing failures and rejections stop the message's delivery. Once
   * the context closes, another server instance receives each message after its ack wait.
   */
  public synchronized <T extends Message> void consume(
      @NonNull NatsSubject.WorkQueue<T> queue, @NonNull WorkReceiver<T> receiver) {
    registrations.add(
        new WorkConsumer<>(
            queue,
            (tokens, message) -> closing ? WorkOutcome.RETRY : receiver.receive(tokens, message)));
  }

  /**
   * Hands every message on the subject to the receiver until the listen closes, on one thread that
   * every listen shares. Unlike a receiver, a listen opens and closes at any time.
   */
  public synchronized <T extends Message> NatsListen listen(
      @NonNull NatsSubject<T> subject, @NonNull Consumer<T> receiver) {
    var listen = new Listen(new Receiver<>(subject, receiver));
    listens.add(listen);
    if (listenDispatcher != null) {
      listen.open(listenDispatcher);
    }

    return () -> stopListening(listen);
  }

  private synchronized void stopListening(Listen listen) {
    if (listens.remove(listen)) {
      listen.close();
    }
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

  // The background schedulers stop when the context closes, so new work would lose its side
  // effects. NATS stays connected until the web server stops.
  @Override
  public void onApplicationEvent(ContextClosedEvent event) {
    closing = true;
  }

  @Override
  public boolean isRunning() {
    return current.get() != null;
  }

  // Starts before the web server takes requests and stops once the web server has stopped, so a
  // request that ends during the web server's graceful shutdown still publishes its messages.
  @Override
  public int getPhase() {
    return WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE - 1;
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
        if (current.get() != this) {
          return;
        }

        var reconnected = connected == subscribedConnection;
        subscribedConnection = connected;
        registrations.forEach(registration -> registration.connected(connected, reconnected));
        if (!reconnected) {
          listenDispatcher = connected.createDispatcher();
          listens.forEach(listen -> listen.open(listenDispatcher));
        }
      }
    }
  }

  private static <T extends Message> Optional<T> parse(
      String subject, Parser<T> parser, byte[] data) {
    try {
      return Optional.of(parser.parseFrom(data));
    } catch (InvalidProtocolBufferException e) {
      log.warn("Skipped a message on {} that is not a valid message of its type.", subject, e);
      return Optional.empty();
    }
  }

  private interface Registration {

    // Runs at each connection; reconnected tells that the client restored the subscriptions.
    void connected(Connection connected, boolean reconnected);
  }

  private record Receiver<T extends Message>(NatsSubject<T> subject, Consumer<T> receiver)
      implements Registration {

    @Override
    public void connected(Connection connected, boolean reconnected) {
      if (reconnected) {
        return;
      }

      connected.createDispatcher(handler()).subscribe(subject.name());
    }

    private MessageHandler handler() {
      return message ->
          parse(subject.name(), subject.parser(), message.getData()).ifPresent(receiver);
    }
  }

  private record Responder<Q extends Message, R extends Message>(
      NatsSubject.Request<Q, R> subject, Function<Q, R> responder) implements Registration {

    @Override
    public void connected(Connection connected, boolean reconnected) {
      if (reconnected) {
        return;
      }

      connected
          .createDispatcher(message ->
              parse(subject.name(), subject.parser(), message.getData())
                  .map(responder)
                  .ifPresent(
                      reply -> connected.publish(message.getReplyTo(), subject.encodeReply(reply))))
          .subscribe(subject.name(), SERVER_INSTANCES);
    }
  }

  // At each connection, sets up the stream and consumer again in case NATS lost them, and starts a
  // new pull, since NATS drops a pull's requests at a reconnect. JetStream can refuse the setup
  // while the connection stays open, as while it elects a leader, so a refused setup tries again.
  private static final class WorkConsumer<T extends Message> implements Registration {

    private final NatsSubject.WorkQueue<T> queue;
    private final WorkReceiver<T> receiver;
    private Connection latest;
    private Dispatcher dispatcher;
    private MessageConsumer pull;
    private boolean pulling;
    private boolean retrying;

    private WorkConsumer(NatsSubject.WorkQueue<T> queue, WorkReceiver<T> receiver) {
      this.queue = queue;
      this.receiver = receiver;
    }

    @Override
    public synchronized void connected(Connection connected, boolean reconnected) {
      latest = connected;
      if (!reconnected) {
        dispatcher = connected.createDispatcher();
      }

      pulling = setUp();
      if (!pulling && !retrying) {
        retrying = true;
        Thread.ofVirtual().name("nats-work-queue-setup").start(this::retrySetUp);
      }
    }

    private void retrySetUp() {
      try {
        do {
          Thread.sleep(SETUP_RETRY_DELAY);
        } while (isStillRefused());
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }

    private synchronized boolean isStillRefused() {
      var open = latest.getStatus() != Connection.Status.CLOSED;
      if (open && !pulling) {
        pulling = setUp();
      }

      retrying = open && !pulling;
      return retrying;
    }

    private boolean setUp() {
      try {
        var management = latest.jetStreamManagement();
        createOrUpdateStream(management);
        management.addOrUpdateConsumer(
            queue.stream(), ConsumerConfiguration.builder().durable(SERVER_INSTANCES).build());
        if (pull != null) {
          closeReplaced(pull);
        }

        pull =
            latest
                .getStreamContext(queue.stream())
                .getConsumerContext(SERVER_INSTANCES)
                .consume(
                    dispatcher,
                    message -> {
                      switch (outcome(message.getSubject(), message.getData())) {
                        case DONE -> message.ack();
                        case REJECTED -> message.term();
                        case RETRY -> {
                          // JetStream delivers the message again once its ack wait ends.
                        }
                      }
                    });
        return true;
      } catch (IOException | JetStreamApiException e) {
        log.error("Could not consume the work queue {}.", queue, e);
        return false;
      }
    }

    private void closeReplaced(MessageConsumer replaced) {
      try {
        replaced.close();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      } catch (Exception e) {
        log.warn("Could not close the replaced pull of the work queue {}.", queue, e);
      }
    }

    // Several server instances run this at once. Adding an identical stream succeeds.
    private void createOrUpdateStream(JetStreamManagement management)
        throws IOException, JetStreamApiException {
      var configuration =
          StreamConfiguration.builder()
              .name(queue.stream())
              .subjects(queue.name())
              .retentionPolicy(RetentionPolicy.WorkQueue)
              .maxMessagesPerSubject(1)
              .build();
      try {
        management.addStream(configuration);
      } catch (JetStreamApiException e) {
        if (e.getApiErrorCode() != STREAM_NAME_IN_USE) {
          throw e;
        }

        management.updateStream(configuration);
      }
    }

    private WorkOutcome outcome(String subject, byte[] data) {
      var tokens = List.of(subject.substring(queue.prefix().length() + 1).split("\\.", -1));
      return parse(subject, queue.parser(), data)
          .map(message -> receiver.receive(tokens, message))
          .orElse(WorkOutcome.REJECTED);
    }
  }

  // A closed connection refuses a subscription and its removal. The next connection opens every
  // listen again, and a closed connection keeps none of its subscriptions.
  private static final class Listen {

    private final Receiver<?> receiver;
    private Dispatcher dispatcher;
    private Subscription subscription;

    private Listen(Receiver<?> receiver) {
      this.receiver = receiver;
    }

    private void open(Dispatcher shared) {
      dispatcher = shared;
      try {
        subscription = shared.subscribe(receiver.subject().name(), receiver.handler());
      } catch (IllegalStateException _) {
        subscription = null;
      }
    }

    private void close() {
      if (subscription == null) {
        return;
      }

      try {
        dispatcher.unsubscribe(subscription);
      } catch (IllegalStateException _) {
        // The connection closed, and its subscriptions with it.
      }
    }
  }
}
