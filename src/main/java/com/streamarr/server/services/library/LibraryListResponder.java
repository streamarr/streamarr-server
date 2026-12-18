package com.streamarr.server.services.library;

import com.google.protobuf.ByteString;
import com.streamarr.librarywatcher.v1.LibraryFolder;
import com.streamarr.librarywatcher.v1.LibraryListReply;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/** Answers the library watcher's request for every library's id and folder (ADR 0121). */
@Component
@ConditionalOnNats
public class LibraryListResponder {

  private final LibraryRepository libraries;

  @Builder
  LibraryListResponder(@NonNull NatsMessaging nats, @NonNull LibraryRepository libraries) {
    this.libraries = libraries;
    nats.respond(NatsSubject.LIBRARY_LIST, _ -> libraryList());
  }

  private LibraryListReply libraryList() {
    var reply = LibraryListReply.newBuilder();
    for (var library : libraries.findAll()) {
      reply.addLibraries(
          LibraryFolder.newBuilder()
              .setLibraryId(library.getId().toString())
              .setFolder(ByteString.copyFrom(FilepathCodec.pathBytesOf(library.getFilepathUri()))));
    }

    return reply.build();
  }
}
