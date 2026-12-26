package com.streamarr.server.services.streaming.signed;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.EncoderInventory.Scope;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.exceptions.StreamSessionStartsLaterException;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.MissingStreamSessions;
import com.streamarr.server.services.streaming.PlaybackAuthorityGate;
import com.streamarr.server.services.streaming.StreamRequestUrl;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.SubtitleRenditionSource;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.SignedChoice;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionAgainCommand;
import com.streamarr.server.services.streaming.probe.PlaybackProbeService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Starts a stream session and its playback session again from the signed decisions in its stream
 * URL when this process holds neither, as after a restart (ADR 0119). One request starts them, and
 * every other request for the stream session waits as a held segment request (ADR 0019).
 */
@Service
@RequiredArgsConstructor
public class StreamSessionRestarts implements MissingStreamSessions {

  @NonNull private final SignedDecisionsService signedDecisionsService;
  @NonNull private final StreamingService streamingService;
  @NonNull private final PlaybackSessionService playbackSessions;
  @NonNull private final PlaybackAuthorityGate authorityGate;
  @NonNull private final MediaFileRepository mediaFiles;
  @NonNull private final PlaybackProbeService probes;
  @NonNull private final SubtitleRenditionSource subtitleRenditions;
  @NonNull private final ConnectedWorkers connectedWorkers;
  @NonNull private final HeldSegmentRequests heldRequests;
  @NonNull private final StreamingProperties properties;
  @NonNull private final Clock clock;

  private final ConcurrentHashMap<UUID, Object> restarting = new ConcurrentHashMap<>();

  /**
   * Holds the stream session on return unless its signed decisions or live authority refuse it.
   * Throws {@link AuthorizationUnavailableException} without PostgreSQL and {@link
   * StreamSessionStartsLaterException} before a worker session opens or at a shutdown.
   */
  @Override
  public boolean ensureStreamSessionPresent(
      @NonNull UUID streamSessionId,
      @NonNull Supplier<StreamRequestUrl> url,
      @NonNull AuthenticatedIdentity identity) {
    while (!holds(streamSessionId)) {
      var restart = new Object();
      if (restarting.putIfAbsent(streamSessionId, restart) == null) {
        restartAsTheOnlyRequest(streamSessionId, url.get(), identity, restart);
        return holds(streamSessionId);
      }

      awaitTheRestart(streamSessionId);
    }

    return true;
  }

  private boolean holds(UUID streamSessionId) {
    return streamingService.findSession(streamSessionId).isPresent();
  }

  private void restartAsTheOnlyRequest(
      UUID streamSessionId, StreamRequestUrl url, AuthenticatedIdentity identity, Object restart) {
    try {
      startAgain(url, identity);
    } finally {
      restarting.remove(streamSessionId, restart);
      heldRequests.wakeRestart(streamSessionId);
    }
  }

  // Takes the wake before it looks, so a restart that ends or a shutdown that begins meanwhile
  // still wakes it. A shutdown ends the request even when the restart ended first (ADR 0019).
  private void awaitTheRestart(UUID streamSessionId) {
    try (var wake = heldRequests.nextRestartWake(streamSessionId)) {
      if (restarting.containsKey(streamSessionId) && !heldRequests.isShuttingDown()) {
        wake.await();
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      throw new StreamSessionStartsLaterException();
    }

    if (heldRequests.isShuttingDown()) {
      throw new StreamSessionStartsLaterException();
    }
  }

  // Signed decisions that do not verify end the request before any PostgreSQL query (ADR 0018).
  private void startAgain(StreamRequestUrl url, AuthenticatedIdentity identity) {
    if (!(signedDecisionsService.verify(url, identity)
        instanceof SignedDecisionsVerification.Verified(var decisions))) {
      return;
    }

    if (!allowed(identity) || playbackSessions.holds(decisions.playbackSessionId())) {
      return;
    }

    if (decisions.delivery() instanceof SignedDecisions.Hls && !connectedWorkers.isHealthy()) {
      throw new StreamSessionStartsLaterException();
    }

    replayed(decisions, identity)
        .ifPresent(session -> {
          session.keepSignedDecisions(url::signedDecisions);
          playbackSessions.startAgain(
              StartPlaybackSessionAgainCommand.builder()
                  .playbackSessionId(decisions.playbackSessionId())
                  .identity(identity)
                  .streamSession(session)
                  .signedChoice(SignedChoice.of(choiceThatPlays(session)))
                  .build());
        });
  }

  // Direct play and a copy alone have no ladder. In Auto, a copy lists lower variants beside it
  // (ADR 0050).
  private static VideoQuality choiceThatPlays(StreamSession session) {
    return session.getVariants().isEmpty() ? VideoQuality.ORIGINAL : VideoQuality.AUTO;
  }

  // PostgreSQL that fails after the live check delays the restart, as when it cannot decide live
  // authority (ADR 0119). Every other failure stays visible.
  private Optional<StreamSession> replayed(
      SignedDecisions decisions, AuthenticatedIdentity identity) {
    try {
      var mediaFile = mediaFiles.findById(decisions.mediaFileId());
      if (mediaFile.isEmpty()) {
        return Optional.empty();
      }

      if (!(probes.read(mediaFile.get().getId()) instanceof Outcome.Accepted(var probe))) {
        return Optional.empty();
      }

      return StreamSessionReplay.of(decisions, storedSource(mediaFile.get(), probe, identity));
    } catch (TransientDataAccessException
        | DataAccessResourceFailureException
        | CannotCreateTransactionException unavailable) {
      throw new StreamSessionStartsLaterException(unavailable);
    }
  }

  private StreamSessionReplay.StoredSource storedSource(
      MediaFile mediaFile, MediaProbe probe, AuthenticatedIdentity identity) {
    var sourcePath = FilepathCodec.decode(mediaFile.getFilepathUri());
    return StreamSessionReplay.StoredSource.builder()
        .authority(identity.playbackAuthority())
        .sourcePath(sourcePath)
        .sourceFile(snapshotOf(sourcePath))
        .probe(probe)
        .subtitles(sessionProbe -> subtitleRenditions.subtitlesOf(mediaFile, sessionProbe))
        .verifiedEncoders(decision -> connectedWorkers.encoders(Scope.VERIFIED, decision))
        .targetSegmentDuration(properties.targetSegmentDuration())
        .now(clock.instant())
        .build();
  }

  // A file replaced at the same path before a scan still has the stored probe's old snapshot.
  private static Optional<SourceFileSnapshot> snapshotOf(Path sourcePath) {
    try {
      return Optional.of(
          SourceFileSnapshot.of(Files.readAttributes(sourcePath, BasicFileAttributes.class)));
    } catch (IOException _) {
      return Optional.empty();
    }
  }

  private boolean allowed(AuthenticatedIdentity identity) {
    return switch (authorityGate.decide(identity, identity.playbackAuthority())) {
      case ALLOWED -> true;
      case DENIED -> false;
      case UNAVAILABLE -> throw new AuthorizationUnavailableException();
    };
  }
}
