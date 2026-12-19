package com.streamarr.server.services.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.ByteString;
import com.streamarr.librarywatcher.v1.FileChange;
import com.streamarr.librarywatcher.v1.FileChangeKind;
import com.streamarr.server.fixtures.LibraryFileSubject;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.ProxiedNatsServer;
import com.streamarr.server.fixtures.ReportingLibraryWatcher;
import com.streamarr.server.properties.NatsProperties;
import io.nats.client.api.RetentionPolicy;
import io.nats.client.api.StreamConfiguration;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("IntegrationTest")
@DisplayName("NATS Work Queue Integration Tests")
class NatsWorkQueueIT {

  private static final Duration BOUND = Duration.ofSeconds(30);
  private static final UUID LIBRARY_ID = UUID.randomUUID();

  private final List<NatsMessaging> serverInstances = new ArrayList<>();
  private NatsServerContainer nats;

  @BeforeEach
  void startNats() {
    nats = NatsServerContainer.dedicated();
    nats.start();
  }

  @AfterEach
  void stopNats() {
    serverInstances.forEach(NatsMessaging::stop);
    nats.stop();
  }

  @Test
  @DisplayName("Should deliver only the newest change of a path when changes wait for a consumer")
  void shouldDeliverOnlyTheNewestChangeOfAPathWhenChangesWaitForAConsumer() throws Exception {
    var received = new LinkedBlockingQueue<FileChange>();
    var serverInstance = serverInstance(done(received));
    serverInstance.start();
    try (var watcher = ReportingLibraryWatcher.connect(nats)) {
      await().atMost(BOUND).until(() -> nats.clientConnections().open() == 2);
      serverInstance.stop();
      await().atMost(BOUND).until(() -> nats.clientConnections().open() == 1);
      watcher.reportChanged(LIBRARY_ID, Path.of("/media/film.mkv"));
      watcher.reportDeleted(LIBRARY_ID, Path.of("/media/film.mkv"));
      watcher.reportChanged(LIBRARY_ID, Path.of("/media/other.mkv"));

      serverInstance.start();
      watcher.awaitHandled();
    }

    assertThat(received)
        .containsExactlyInAnyOrder(
            change("/media/film.mkv", FileChangeKind.FILE_CHANGE_KIND_DELETED),
            change("/media/other.mkv", FileChangeKind.FILE_CHANGE_KIND_CHANGED));
  }

  @Test
  @DisplayName(
      "Should deliver changes to a second server instance when the first instance created the"
          + " work queue and stopped")
  void
      shouldDeliverChangesToASecondServerInstanceWhenTheFirstInstanceCreatedTheWorkQueueAndStopped()
          throws Exception {
    var first = serverInstance(done(new LinkedBlockingQueue<>()));
    first.start();
    try (var watcher = ReportingLibraryWatcher.connect(nats)) {
      var received = new LinkedBlockingQueue<FileChange>();
      var second = serverInstance(done(received));
      second.start();
      await().atMost(BOUND).until(() -> nats.clientConnections().open() == 3);
      first.stop();
      await().atMost(BOUND).until(() -> nats.clientConnections().open() == 2);

      watcher.reportChanged(LIBRARY_ID, Path.of("/media/film.mkv"));

      assertThat(take(received))
          .isEqualTo(change("/media/film.mkv", FileChangeKind.FILE_CHANGE_KIND_CHANGED));
      watcher.awaitHandled();
    }
  }

  @Test
  @DisplayName(
      "Should keep one message per subject when a server instance connects to an older stream")
  void shouldKeepOneMessagePerSubjectWhenAServerInstanceConnectsToAnOlderStream() throws Exception {
    try (var otherProcess = nats.connect()) {
      var management = otherProcess.jetStreamManagement();
      management.addStream(
          StreamConfiguration.builder()
              .name(ReportingLibraryWatcher.STREAM)
              .subjects("streamarr.library.files.>")
              .retentionPolicy(RetentionPolicy.WorkQueue)
              .build());

      serverInstance(done(new LinkedBlockingQueue<>())).start();

      await()
          .atMost(BOUND)
          .until(
              () ->
                  management
                          .getStreamInfo(ReportingLibraryWatcher.STREAM)
                          .getConfiguration()
                          .getMaxMsgsPerSubject()
                      == 1);
    }
  }

  @Test
  @DisplayName(
      "Should deliver changes when JetStream refuses the work queue at connection and accepts it"
          + " later")
  void shouldDeliverChangesWhenJetStreamRefusesTheWorkQueueAtConnectionAndAcceptsItLater()
      throws Exception {
    try (var otherProcess = nats.connect()) {
      var management = otherProcess.jetStreamManagement();
      // JetStream refuses a stream whose subjects overlap another stream's.
      management.addStream(
          StreamConfiguration.builder()
              .name("OVERLAPPING")
              .subjects("streamarr.library.>")
              .build());
      var refusalsBefore = management.getAccountStatistics().getApi().getErrorCount();
      var received = new LinkedBlockingQueue<FileChange>();
      serverInstance(done(received)).start();
      await()
          .atMost(BOUND)
          .until(() -> management.getAccountStatistics().getApi().getErrorCount() > refusalsBefore);

      management.deleteStream("OVERLAPPING");

      try (var watcher = ReportingLibraryWatcher.connect(nats)) {
        watcher.reportChanged(LIBRARY_ID, Path.of("/media/film.mkv"));

        assertThat(take(received))
            .isEqualTo(change("/media/film.mkv", FileChangeKind.FILE_CHANGE_KIND_CHANGED));
      }
    }
  }

  @Test
  @DisplayName("Should deliver changes when the server instance's connection is cut and restored")
  void shouldDeliverChangesWhenTheServerInstancesConnectionIsCutAndRestored() throws Exception {
    try (var proxied = ProxiedNatsServer.start()) {
      var received = new LinkedBlockingQueue<FileChange>();
      serverInstance(proxied.url(), done(received)).start();
      try (var watcher = ReportingLibraryWatcher.connect(proxied.server())) {
        cutAndRestore(proxied, () -> {});

        watcher.reportChanged(LIBRARY_ID, Path.of("/media/film.mkv"));

        assertThat(take(received))
            .isEqualTo(change("/media/film.mkv", FileChangeKind.FILE_CHANGE_KIND_CHANGED));
      }
    }
  }

  @Test
  @DisplayName(
      "Should deliver changes when NATS loses the work queue while the server instance's connection"
          + " is cut")
  void shouldDeliverChangesWhenNatsLosesTheWorkQueueWhileTheServerInstancesConnectionIsCut()
      throws Exception {
    try (var proxied = ProxiedNatsServer.start();
        var otherProcess = proxied.server().connect()) {
      var received = new LinkedBlockingQueue<FileChange>();
      serverInstance(proxied.url(), done(received)).start();
      ReportingLibraryWatcher.connect(proxied.server()).close();

      cutAndRestore(
          proxied,
          () -> otherProcess.jetStreamManagement().deleteStream(ReportingLibraryWatcher.STREAM));

      try (var watcher = ReportingLibraryWatcher.connect(proxied.server())) {
        watcher.reportChanged(LIBRARY_ID, Path.of("/media/film.mkv"));

        assertThat(take(received))
            .isEqualTo(change("/media/film.mkv", FileChangeKind.FILE_CHANGE_KIND_CHANGED));
      }
    }
  }

  @Test
  @DisplayName(
      "Should hold no more dispatcher threads when the server instance's connection is cut and"
          + " restored")
  void shouldHoldNoMoreDispatcherThreadsWhenTheServerInstancesConnectionIsCutAndRestored()
      throws Exception {
    try (var proxied = ProxiedNatsServer.start();
        var otherProcess = proxied.server().connect()) {
      var dispatcher = otherProcess.createDispatcher().getClass();
      var received = new LinkedBlockingQueue<FileChange>();
      serverInstance(proxied.url(), done(received)).start();
      try (var watcher = ReportingLibraryWatcher.connect(proxied.server())) {
        watcher.reportChanged(LIBRARY_ID, Path.of("/media/film.mkv"));
        take(received);
        var before = threadsRunning(dispatcher);

        cutAndRestore(proxied, () -> {});
        watcher.reportChanged(LIBRARY_ID, Path.of("/media/other.mkv"));
        take(received);

        assertThat(before).isPositive();
        assertThat(threadsRunning(dispatcher)).isLessThanOrEqualTo(before);
      }
    }
  }

  @Test
  @DisplayName(
      "Should hold no more subscriptions when the server instance's connection is restored while"
          + " it processes a change")
  void
      shouldHoldNoMoreSubscriptionsWhenTheServerInstancesConnectionIsRestoredWhileItProcessesAChange()
          throws Exception {
    try (var proxied = ProxiedNatsServer.start()) {
      var held = change("/media/held.mkv", FileChangeKind.FILE_CHANGE_KIND_CHANGED);
      var holding = new CompletableFuture<Void>();
      var release = new CompletableFuture<Void>();
      var received = new LinkedBlockingQueue<FileChange>();
      var serverInstance =
          serverInstance(
              proxied.url(),
              (_, change) -> {
                if (change.equals(held)) {
                  holding.complete(null);
                  release.join();
                }

                received.add(change);
                return WorkOutcome.DONE;
              });
      var reconnected = new CompletableFuture<Void>();
      serverInstance.whenReconnected(() -> reconnected.complete(null));
      serverInstance.start();
      try (var watcher = ReportingLibraryWatcher.connect(proxied.server())) {
        watcher.reportChanged(LIBRARY_ID, Path.of("/media/film.mkv"));
        take(received);
        var before = proxied.server().clientSubscriptions();

        try {
          watcher.reportChanged(LIBRARY_ID, Path.of("/media/held.mkv"));
          holding.get(BOUND.toMillis(), TimeUnit.MILLISECONDS);
          cutAndRestore(proxied, () -> {});
          reconnected.get(BOUND.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
          release.complete(null);
        }

        watcher.reportChanged(LIBRARY_ID, Path.of("/media/other.mkv"));
        watcher.awaitHandled();

        assertThat(proxied.server().clientSubscriptions()).isEqualTo(before);
      }
    }
  }

  // The NATS client runs each dispatcher on a thread of its own until the dispatcher closes.
  private static long threadsRunning(Class<?> code) {
    return Thread.getAllStackTraces().values().stream()
        .filter(
            stack ->
                Arrays.stream(stack).anyMatch(frame -> frame.getClassName().equals(code.getName())))
        .count();
  }

  // Waits until NATS has dropped the server instance's connection, so the client reconnects.
  private static void cutAndRestore(ProxiedNatsServer proxied, WhileCut whileCut) throws Exception {
    var others = proxied.server().clientConnections().open() - 1;
    proxied.cut();
    await().atMost(BOUND).until(() -> proxied.server().clientConnections().open() == others);
    whileCut.run();
    proxied.restore();
  }

  @FunctionalInterface
  private interface WhileCut {
    void run() throws Exception;
  }

  @Test
  @DisplayName("Should stop delivering a message when the message is not of its subject's type")
  void shouldStopDeliveringAMessageWhenTheMessageIsNotOfItsSubjectsType() throws Exception {
    var received = new LinkedBlockingQueue<FileChange>();
    serverInstance(done(received)).start();
    try (var watcher = ReportingLibraryWatcher.connect(nats)) {
      var pathBytes = "/media/film.mkv".getBytes(StandardCharsets.UTF_8);
      // A length-delimited field that claims five bytes but carries one.
      var truncated = new byte[] {0x0A, 0x05, 0x01};

      watcher.publish(LibraryFileSubject.of(LIBRARY_ID, pathBytes), truncated);
      watcher.reportChanged(LIBRARY_ID, Path.of("/media/other.mkv"));

      assertThat(take(received))
          .isEqualTo(change("/media/other.mkv", FileChangeKind.FILE_CHANGE_KIND_CHANGED));
      watcher.awaitHandled();
    }

    assertThat(received).isEmpty();
  }

  @Test
  @DisplayName("Should stop delivering a message when the receiver rejects it")
  void shouldStopDeliveringAMessageWhenTheReceiverRejectsIt() throws Exception {
    var deliveries = new AtomicInteger();
    serverInstance(
            (_, _) -> {
              deliveries.incrementAndGet();
              return WorkOutcome.REJECTED;
            })
        .start();
    try (var watcher = ReportingLibraryWatcher.connect(nats)) {
      watcher.reportChanged(LIBRARY_ID, Path.of("/media/film.mkv"));

      watcher.awaitHandled();
    }

    assertThat(deliveries).hasValue(1);
  }

  @Test
  @DisplayName("Should hand the receiver the library and path hash when a change arrives")
  void shouldHandTheReceiverTheLibraryAndPathHashWhenAChangeArrives() throws Exception {
    var tokens = new LinkedBlockingQueue<List<String>>();
    serverInstance(
            (subjectTokens, _) -> {
              tokens.add(subjectTokens);
              return WorkOutcome.DONE;
            })
        .start();
    try (var watcher = ReportingLibraryWatcher.connect(nats)) {
      watcher.reportChanged(LIBRARY_ID, Path.of("/media/film.mkv"));

      assertThat(take(tokens))
          .containsExactly(
              LIBRARY_ID.toString(),
              "d1b37919088f8e49902dba276c17df33ce9ab6cde4dbfd8872af4aab7e72bf42");
    }
  }

  private NatsMessaging serverInstance(WorkReceiver<FileChange> receiver) {
    return serverInstance(nats.url(), receiver);
  }

  private NatsMessaging serverInstance(String url, WorkReceiver<FileChange> receiver) {
    var serverInstance = new NatsMessaging(new NatsProperties(url));
    serverInstance.consume(NatsSubject.LIBRARY_FILES, receiver);
    serverInstances.add(serverInstance);
    return serverInstance;
  }

  private static WorkReceiver<FileChange> done(BlockingQueue<FileChange> received) {
    return (_, change) -> {
      received.add(change);
      return WorkOutcome.DONE;
    };
  }

  private static FileChange change(String path, FileChangeKind kind) {
    return FileChange.newBuilder().setPath(ByteString.copyFromUtf8(path)).setKind(kind).build();
  }

  private static <T> T take(BlockingQueue<T> received) throws InterruptedException {
    var next = received.poll(BOUND.toMillis(), TimeUnit.MILLISECONDS);
    assertThat(next).as("a delivery within %s", BOUND).isNotNull();
    return next;
  }
}
