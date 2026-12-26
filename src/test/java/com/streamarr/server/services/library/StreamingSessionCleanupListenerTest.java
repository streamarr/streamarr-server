package com.streamarr.server.services.library;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.RemovedMediaFileSessionsFixture.removedMediaFileSessionsBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.services.events.library.LibraryRemovedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.PlaybackSessionClose;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Streaming Session Cleanup Listener Tests")
class StreamingSessionCleanupListenerTest {

  private final FakeStreamingService fakeStreamingService = new FakeStreamingService();
  private final StreamingSessionCleanupListener listener =
      new StreamingSessionCleanupListener(
          removedMediaFileSessionsBuilder(fakeStreamingService).build());

  @Test
  @DisplayName("Should finish media cleanup when closing logical playback throws")
  void shouldFinishMediaCleanupWhenClosingLogicalPlaybackThrows() {
    var streams = new FakeCreatingStreamingService();
    var playback = playbackServiceBuilder(streams).build();
    var command = startPlaybackBuilder().build();
    var initial = acceptedPlayback(playback.start(command));
    streams.addSession(buildSessionForMediaFile(command.mediaFileId()));
    streams.failNextEnd(initial.currentFormatAttempt().streamSessionId());

    new StreamingSessionCleanupListener(
            removedMediaFileSessionsBuilder(streams).playbackSessionService(playback).build())
        .onLibraryRemoved(
            new LibraryRemovedEvent(UUID.randomUUID(), Set.of(command.mediaFileId())));

    assertThat(playback.access(playbackRequest(initial, command))).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should close pending playback for removed media and keep unrelated playback when its library"
          + " is removed")
  void shouldClosePendingPlaybackForRemovedMediaAndKeepUnrelatedPlaybackWhenItsLibraryIsRemoved() {
    var streams = new FakeCreatingStreamingService();
    var work = new ArrayDeque<Runnable>();
    var playback = playbackServiceBuilder(streams).executor(work::add).build();
    var removed = startPlaybackBuilder().build();
    var initial = acceptedPlayback(playback.start(removed));
    var unrelated = startPlaybackBuilder().build();
    var retained = acceptedPlayback(playback.start(unrelated));
    var oldChild = initial.currentFormatAttempt().registration();
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(oldChild, UUID.randomUUID(), "default"));
    streams.endStreamSession(oldChild);
    assertThat(
            playback.access(playbackRequest(initial, removed)).orElseThrow().currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Pending.class);

    new StreamingSessionCleanupListener(
            removedMediaFileSessionsBuilder(streams).playbackSessionService(playback).build())
        .onLibraryRemoved(
            new LibraryRemovedEvent(UUID.randomUUID(), Set.of(removed.mediaFileId())));
    work.forEach(Runnable::run);

    assertThat(playback.access(playbackRequest(initial, removed))).isEmpty();
    assertThat(playback.access(playbackRequest(retained, unrelated))).contains(retained);
    assertThat(streams.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactly(retained.currentFormatAttempt().streamSessionId());
  }

  @Test
  @DisplayName(
      "Should terminate streaming sessions matching media file IDs when LibraryRemovedEvent is received")
  void shouldTerminateMatchingSessionsWhenLibraryRemovedEventReceived() {
    var mediaFileId = UUID.randomUUID();
    var session = buildSessionForMediaFile(mediaFileId);
    fakeStreamingService.addSession(session);

    var event = new LibraryRemovedEvent(UUID.randomUUID(), Set.of(mediaFileId));
    listener.onLibraryRemoved(event);

    assertThat(fakeStreamingService.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should not terminate sessions for unrelated media files when LibraryRemovedEvent is received")
  void shouldNotTerminateUnrelatedSessionsWhenLibraryRemovedEventReceived() {
    var unrelatedMediaFileId = UUID.randomUUID();
    var unrelatedSession = buildSessionForMediaFile(unrelatedMediaFileId);
    fakeStreamingService.addSession(unrelatedSession);

    var removedMediaFileId = UUID.randomUUID();
    var event = new LibraryRemovedEvent(UUID.randomUUID(), Set.of(removedMediaFileId));
    listener.onLibraryRemoved(event);

    assertThat(fakeStreamingService.getAllSessions()).hasSize(1);
    assertThat(fakeStreamingService.getAllSessions().iterator().next().getMediaFileId())
        .isEqualTo(unrelatedMediaFileId);
  }

  @Test
  @DisplayName("Should terminate no session when a removed library has no media files")
  void shouldTerminateNoSessionWhenARemovedLibraryHasNoMediaFiles() {
    var session = buildSessionForMediaFile(UUID.randomUUID());
    fakeStreamingService.addSession(session);

    var event = new LibraryRemovedEvent(UUID.randomUUID(), Set.of());
    listener.onLibraryRemoved(event);

    assertThat(fakeStreamingService.getAllSessions()).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should close the removed media's playback and return normally when listing the stream"
          + " sessions fails")
  void shouldCloseTheRemovedMediasPlaybackAndReturnNormallyWhenListingTheStreamSessionsFails() {
    var streams = new FakeCreatingStreamingService();
    var playback = playbackServiceBuilder(streams).build();
    var command = startPlaybackBuilder().build();
    var initial = acceptedPlayback(playback.start(command));
    streams.afterNextSnapshot(() -> {
      throw new IllegalStateException("The stream session registry is unavailable");
    });
    var cleanup =
        new StreamingSessionCleanupListener(
            removedMediaFileSessionsBuilder(streams).playbackSessionService(playback).build());

    assertThatCode(() ->
            cleanup.onLibraryRemoved(
                new LibraryRemovedEvent(UUID.randomUUID(), Set.of(command.mediaFileId()))))
        .doesNotThrowAnyException();
    assertThat(playback.access(playbackRequest(initial, command))).isEmpty();
  }

  private StreamSession buildSessionForMediaFile(UUID mediaFileId) {
    return StreamSessionFixture.defaultSessionBuilder().mediaFileId(mediaFileId).build();
  }

  private static class FakeStreamingService implements StreamingService {

    private final ConcurrentHashMap<UUID, StreamSession> sessions = new ConcurrentHashMap<>();

    void addSession(StreamSession session) {
      sessions.put(session.getStreamSessionId(), session);
    }

    @Override
    public Outcome<StreamSession, CreateStreamSessionRejection> createSession(
        CreateStreamSessionCommand command) {
      throw new UnsupportedOperationException();
    }

    @Override
    public StreamSessionAccess accessSession(PlaybackRequest request) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean startAgain(StreamSession session) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void endStreamSessions(Collection<StreamSessionRegistration> registrations) {
      registrations.forEach(registration -> sessions.remove(registration.streamSessionId()));
    }

    @Override
    public boolean endSessionIfLastAccessedBefore(
        StreamSessionRegistration registration, Instant cutoff, PlaybackSessionClose close) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean evictSessionIfLastAccessedBefore(
        StreamSessionRegistration registration, Instant cutoff, PlaybackSessionClose close) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean hasConnectedWorker() {
      return true;
    }

    @Override
    public Collection<StreamSession> getAllSessions() {
      return sessions.values();
    }

    @Override
    public int getActiveSessionCount() {
      return sessions.size();
    }
  }
}
