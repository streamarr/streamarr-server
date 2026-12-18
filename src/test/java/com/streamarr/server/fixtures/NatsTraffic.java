package com.streamarr.server.fixtures;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import com.google.protobuf.UnknownFieldSet;
import io.nats.client.Connection;
import io.nats.client.Subscription;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeoutException;

/** A subject's messages as another process reads them, each read bounded by one deadline. */
public final class NatsTraffic<T extends Message> {

  public static final Duration BOUND = Duration.ofSeconds(5);
  private static final Duration CONNECT_BOUND = Duration.ofSeconds(30);
  private static final int NEWER_KIND_FIELD = 99;

  private final Subscription subscription;
  private final Parser<T> parser;

  private NatsTraffic(Subscription subscription, Parser<T> parser) {
    this.subscription = subscription;
    this.parser = parser;
  }

  /** Reads the subject's messages from the moment NATS confirms the subscription. */
  public static <T extends Message> NatsTraffic<T> listen(
      Connection connection, String subject, Parser<T> parser) throws InterruptedException {
    var subscription = connection.subscribe(subject);
    try {
      connection.flush(BOUND);
    } catch (TimeoutException e) {
      throw new AssertionError("NATS did not confirm the subscription within " + BOUND, e);
    }

    return new NatsTraffic<>(subscription, parser);
  }

  /**
   * Publishes the probe until the receiver has it. A server instance subscribes on threads of its
   * own, so nothing else tells when it receives.
   */
  public static void publishUntil(
      Connection publisher, String subject, byte[] probe, Callable<Boolean> received) {
    publishUntil(() -> publisher.publish(subject, probe), received);
  }

  /** Publishes until the receiver has a message, for a sender that is itself a server instance. */
  public static void publishUntil(Runnable publish, Callable<Boolean> received) {
    await()
        .atMost(CONNECT_BOUND)
        .until(
            () -> {
              publish.run();
              return received.call();
            });
  }

  /** A field that this version of a contract does not know, carrying a message of a known kind. */
  public static UnknownFieldSet newerKindCarrying(Message candidate) {
    return UnknownFieldSet.newBuilder()
        .addField(
            NEWER_KIND_FIELD,
            UnknownFieldSet.Field.newBuilder().addLengthDelimited(candidate.toByteString()).build())
        .build();
  }

  /** The messages up to and including the expected one. */
  public List<T> through(T expected) throws InterruptedException {
    var receipts = new ArrayList<T>();
    var deadline = System.nanoTime() + BOUND.toNanos();
    while (receipts.isEmpty() || !receipts.getLast().equals(expected)) {
      var remaining = Duration.ofNanos(deadline - System.nanoTime());
      var message = remaining.isPositive() ? subscription.nextMessage(remaining) : null;
      assertThat(message).as("%s within %s", expected, BOUND).isNotNull();
      receipts.add(parse(message.getData()));
    }

    return receipts;
  }

  private T parse(byte[] data) {
    try {
      return parser.parseFrom(data);
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError("A message on the subject does not parse", e);
    }
  }
}
