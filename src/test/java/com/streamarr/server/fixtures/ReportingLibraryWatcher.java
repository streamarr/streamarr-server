package com.streamarr.server.fixtures;

import static org.awaitility.Awaitility.await;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.librarywatcher.v1.FileChange;
import com.streamarr.librarywatcher.v1.FileChangeKind;
import com.streamarr.librarywatcher.v1.LibraryListReply;
import com.streamarr.librarywatcher.v1.LibraryListRequest;
import com.streamarr.server.services.filepath.FilepathCodec;
import io.nats.client.Connection;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Stands in for the library watcher: a process of its own that requests the library list and
 * reports file changes to the work queue that the server instances create when they connect.
 */
public final class ReportingLibraryWatcher implements AutoCloseable {

  public static final String STREAM = "LIBRARY_FILES";
  public static final String CONSUMER = "streamarr-server";
  private static final Duration BOUND = Duration.ofSeconds(30);

  private final Connection connection;
  private final JetStreamManagement management;

  private ReportingLibraryWatcher(Connection connection) {
    this.connection = connection;
    this.management = unchecked(connection::jetStreamManagement);
  }

  /** Connects once a server instance has created the work queue, and empties the work queue. */
  public static ReportingLibraryWatcher connect(NatsServerContainer nats) {
    var watcher = new ReportingLibraryWatcher(nats.connect());
    await().atMost(BOUND).ignoreExceptions().until(watcher::workQueueExists);
    unchecked(() -> watcher.management.purgeStream(STREAM));
    return watcher;
  }

  public void reportChanged(UUID libraryId, Path path) {
    report(libraryId, path, FileChangeKind.FILE_CHANGE_KIND_CHANGED);
  }

  public void reportDeleted(UUID libraryId, Path path) {
    report(libraryId, path, FileChangeKind.FILE_CHANGE_KIND_DELETED);
  }

  public void report(UUID libraryId, Path path, FileChangeKind kind) {
    var pathBytes = FilepathCodec.pathBytesOf(FilepathCodec.encode(path));
    var change =
        FileChange.newBuilder().setPath(ByteString.copyFrom(pathBytes)).setKind(kind).build();
    publish(LibraryFileSubject.of(libraryId, pathBytes), change.toByteArray());
  }

  /** Publishes the payload as the library watcher would, once JetStream has stored it. */
  public void publish(String subject, byte[] payload) {
    unchecked(() -> connection.jetStream().publish(subject, payload));
  }

  /**
   * Waits until no message waits in the work queue and none awaits its acknowledgment: each was
   * acknowledged or terminated.
   */
  public void awaitHandled() {
    await().atMost(BOUND).until(this::isHandled);
  }

  /** Waits until JetStream has delivered every waiting message to a server instance. */
  public void awaitDelivered() {
    await().atMost(BOUND).until(this::isDelivered);
  }

  /** The number of messages that wait in the work queue, delivered or not. */
  public long waitingMessages() {
    return unchecked(() -> management.getStreamInfo(STREAM).getStreamState().getMsgCount());
  }

  public LibraryListReply requestLibraryList() {
    try {
      var reply =
          connection
              .request(
                  "streamarr.library.list", LibraryListRequest.getDefaultInstance().toByteArray())
              .get(BOUND.toSeconds(), TimeUnit.SECONDS);
      return LibraryListReply.parseFrom(reply.getData());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while requesting the library list.", e);
    } catch (ExecutionException | TimeoutException | InvalidProtocolBufferException e) {
      throw new IllegalStateException("No server instance answered the library list.", e);
    }
  }

  private boolean workQueueExists() throws IOException, JetStreamApiException {
    management.getConsumerInfo(STREAM, CONSUMER);
    return true;
  }

  private boolean isDelivered() throws IOException, JetStreamApiException {
    return management.getConsumerInfo(STREAM, CONSUMER).getNumPending() == 0;
  }

  private boolean isHandled() throws IOException, JetStreamApiException {
    var consumer = management.getConsumerInfo(STREAM, CONSUMER);
    return waitingMessages() == 0 && consumer.getNumAckPending() == 0;
  }

  @Override
  public void close() throws InterruptedException {
    connection.close();
  }

  private interface Call<T> {
    T call() throws IOException, JetStreamApiException;
  }

  private static <T> T unchecked(Call<T> call) {
    try {
      return call.call();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (JetStreamApiException e) {
      throw new IllegalStateException(e);
    }
  }
}
