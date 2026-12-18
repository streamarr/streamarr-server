package com.streamarr.server.services.nats;

import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import com.streamarr.instances.v1.ActiveStreamsSnapshotProto.ActiveStreamsSnapshot;
import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.probe.v1.ProbeEvent;
import com.streamarr.profile.v1.ProfileEvent;
import com.streamarr.subtitle.v1.SubtitleEvent;

/**
 * A NATS subject and the one protobuf message type that it carries. Each subject is defined here
 * once, so a message published or received on a subject must have the subject's type.
 */
public final class NatsSubject<T extends Message> {

  public static final NatsSubject<LibraryEvent> LIBRARY_EVENTS =
      new NatsSubject<>("streamarr.library.events", LibraryEvent.parser());
  public static final NatsSubject<ProbeEvent> PROBE_EVENTS =
      new NatsSubject<>("streamarr.probe.events", ProbeEvent.parser());
  public static final NatsSubject<ProfileEvent> PROFILE_EVENTS =
      new NatsSubject<>("streamarr.profile.events", ProfileEvent.parser());
  public static final NatsSubject<SubtitleEvent> SUBTITLE_EVENTS =
      new NatsSubject<>("streamarr.subtitle.events", SubtitleEvent.parser());

  public static final NatsSubject<ActiveStreamsSnapshot> ACTIVE_STREAMS_SNAPSHOTS =
      new NatsSubject<>("streamarr.instances.snapshots", ActiveStreamsSnapshot.parser());

  private final String name;
  private final Parser<T> parser;

  private NatsSubject(String name, Parser<T> parser) {
    this.name = name;
    this.parser = parser;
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
}
