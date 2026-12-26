package com.streamarr.server.services.nats;

import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import com.streamarr.artwork.v1.ArtworkEvent;
import com.streamarr.instances.v1.ActiveStreamsSnapshotProto.ActiveStreamsSnapshot;
import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.librarywatcher.v1.FileChange;
import com.streamarr.librarywatcher.v1.LibraryListReply;
import com.streamarr.librarywatcher.v1.LibraryListRequest;
import com.streamarr.notification.v1.NotificationEvent;
import com.streamarr.playback.v1.PlaybackSessionProto.PlaybackSessionChanged;
import com.streamarr.playbackreport.v1.PlaybackReportEvent;
import com.streamarr.probe.v1.ProbeEvent;
import com.streamarr.profile.v1.ProfileEvent;
import com.streamarr.scheduler.v1.SchedulerWakeUp;
import com.streamarr.subtitle.v1.SubtitleEvent;
import java.util.UUID;
import lombok.NonNull;

/**
 * A NATS subject and the one protobuf message type that it carries. Each subject is defined here
 * once, so a message published or received on a subject must have the subject's type.
 */
public final class NatsSubject<T extends Message> {

  private static final String SCHEDULER_WAKE_UP_PREFIX = "streamarr.scheduler.wake.";

  public static final NatsSubject<ArtworkEvent> ARTWORK_EVENTS =
      new NatsSubject<>("streamarr.artwork.events", ArtworkEvent.parser());
  public static final NatsSubject<LibraryEvent> LIBRARY_EVENTS =
      new NatsSubject<>("streamarr.library.events", LibraryEvent.parser());
  public static final NatsSubject<NotificationEvent> NOTIFICATION_EVENTS =
      new NatsSubject<>("streamarr.notification.events", NotificationEvent.parser());
  public static final NatsSubject<PlaybackReportEvent> PLAYBACK_REPORT_EVENTS =
      new NatsSubject<>("streamarr.playback_report.events", PlaybackReportEvent.parser());
  public static final NatsSubject<ProbeEvent> PROBE_EVENTS =
      new NatsSubject<>("streamarr.probe.events", ProbeEvent.parser());
  public static final NatsSubject<ProfileEvent> PROFILE_EVENTS =
      new NatsSubject<>("streamarr.profile.events", ProfileEvent.parser());
  public static final NatsSubject<SubtitleEvent> SUBTITLE_EVENTS =
      new NatsSubject<>("streamarr.subtitle.events", SubtitleEvent.parser());

  // Receives the wake-ups of every scheduler; each scheduler's wake-ups go to its own subject.
  public static final NatsSubject<SchedulerWakeUp> SCHEDULER_WAKE_UPS =
      new NatsSubject<>(SCHEDULER_WAKE_UP_PREFIX + "*", SchedulerWakeUp.parser());

  public static final NatsSubject<ActiveStreamsSnapshot> ACTIVE_STREAMS_SNAPSHOTS =
      new NatsSubject<>("streamarr.instances.snapshots", ActiveStreamsSnapshot.parser());

  public static final Request<LibraryListRequest, LibraryListReply> LIBRARY_LIST =
      new Request<>("streamarr.library.list", LibraryListRequest.parser());

  // docs/architecture.adoc defines the subject streamarr.library.files.<libraryId>.<pathHash>.
  public static final WorkQueue<FileChange> LIBRARY_FILES =
      new WorkQueue<>("LIBRARY_FILES", "streamarr.library.files", FileChange.parser());

  private final String name;
  private final Parser<T> parser;

  private NatsSubject(String name, Parser<T> parser) {
    this.name = name;
    this.parser = parser;
  }

  /**
   * The subject on which the server instance that holds a playback session publishes its changes.
   */
  public static NatsSubject<PlaybackSessionChanged> playback(@NonNull UUID playbackSessionId) {
    return new NatsSubject<>(
        "streamarr.playback." + playbackSessionId, PlaybackSessionChanged.parser());
  }

  /**
   * The subject on which the server instance that holds a playback session publishes it when its
   * current stream session gains the text tracks of a finished subtitle extraction.
   */
  public static NatsSubject<PlaybackSessionChanged> playbackSubtitles(
      @NonNull UUID playbackSessionId) {
    return new NatsSubject<>(
        "streamarr.playback." + playbackSessionId + ".subtitles", PlaybackSessionChanged.parser());
  }

  /** The subject of the wake-ups that tell the server instances to check the named scheduler. */
  public static NatsSubject<SchedulerWakeUp> schedulerWakeUps(@NonNull String scheduler) {
    return new NatsSubject<>(SCHEDULER_WAKE_UP_PREFIX + scheduler, SchedulerWakeUp.parser());
  }

  String name() {
    return name;
  }

  Parser<T> parser() {
    return parser;
  }

  @Override
  public String toString() {
    return name;
  }

  /**
   * A subject on which another process sends a request of type {@code Q}, and one server instance
   * answers with a reply of type {@code R} on the reply subject that the request names.
   */
  public static final class Request<Q extends Message, R extends Message> {

    private final String name;
    private final Parser<Q> parser;

    private Request(String name, Parser<Q> parser) {
      this.name = name;
      this.parser = parser;
    }

    String name() {
      return name;
    }

    Parser<Q> parser() {
      return parser;
    }

    byte[] encodeReply(R reply) {
      return reply.toByteArray();
    }

    @Override
    public String toString() {
      return name;
    }
  }

  /**
   * The subjects below a prefix, which a JetStream work queue keeps until one server instance
   * handles each message. The stream keeps only the newest message on each subject.
   */
  public static final class WorkQueue<T extends Message> {

    private final String stream;
    private final String prefix;
    private final Parser<T> parser;

    private WorkQueue(String stream, String prefix, Parser<T> parser) {
      this.stream = stream;
      this.prefix = prefix;
      this.parser = parser;
    }

    String stream() {
      return stream;
    }

    String prefix() {
      return prefix;
    }

    String name() {
      return prefix + ".>";
    }

    Parser<T> parser() {
      return parser;
    }

    @Override
    public String toString() {
      return name();
    }
  }
}
