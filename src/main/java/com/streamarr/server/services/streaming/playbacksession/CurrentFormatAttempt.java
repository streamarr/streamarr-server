package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.LowerVariantEncode;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.playbacksession.FailedFormatAttempt.StreamSessionOutput;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.NotStarted;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/** The format attempt that a playback session plays or waits for, with what holds only for it. */
sealed interface CurrentFormatAttempt {
  StreamSessionRegistration registration();

  /** The playback choice that plays now, which every later format attempt follows (ADR 0052). */
  PlayingChoice choice();

  /** The choice that it plays when it encodes, which the kept-video recovery repeats. */
  PlayingChoice encodeChoice();

  /** The output that it plays, which only a ready stream session tells. */
  default Optional<StreamSessionOutput> output() {
    return switch (this) {
      case Ready playing -> Optional.of(StreamSessionOutput.of(playing.streamSession()));
      case Pending _, Failed _ -> Optional.empty();
    };
  }

  /** The software encode that it continues. A track switch keeps it while it plays (ADR 0100). */
  Optional<SoftwareContinuation> softwareContinuation();

  /** Waits for its planned stream session, and holds what only the start or a refusal settles. */
  @Builder(toBuilder = true)
  record Pending(
      @NonNull PlannedStreamSession planned,
      // The reason that the format attempt before gives this one: its failure, or a track switch
      // that its player could not make in direct play.
      @NonNull Optional<DecisionReason> cause,
      // Only a pending format attempt can be refused, so only the one after a failed software
      // continuation can still end playback with that continuation's failure.
      @NonNull Optional<PlaybackSessionFailure> failedContinuation,
      // A failed switch's stream session named HDR_NOT_KEPT and stored no media segment, so that
      // SDR never played. The next one that starts keeps the name only if it plays SDR too.
      boolean hdrNotKeptNeverPlayed,
      // Its encode continues in software once the playback session adopts it (ADR 0100).
      boolean hardwareEncoderFailed,
      // Its copy alone replaces it once the playback session adopts it (ADR 0086).
      @NonNull Optional<LowerVariantEncode> failedLowerVariant)
      implements CurrentFormatAttempt, StreamSessionRole {

    public Pending {
      if (failedContinuation.isPresent() && !recoversFromAFailedEncode(planned, cause)) {
        throw new IllegalArgumentException(
            "Only a counted recovery from a failed encode can follow a failed continuation");
      }
    }

    private static boolean recoversFromAFailedEncode(
        PlannedStreamSession planned, Optional<DecisionReason> cause) {
      return cause.equals(Optional.of(DecisionReason.ENCODE_FAILED))
          && planned.spendsAFormatAttempt();
    }

    static Pending of(PlannedStreamSession planned, Optional<DecisionReason> cause) {
      return builder()
          .planned(planned)
          .cause(cause)
          .failedContinuation(Optional.empty())
          .failedLowerVariant(Optional.empty())
          .build();
    }

    /** A worker's failure replaces its stream session as soon as the playback session adopts it. */
    boolean isReplacedOnceAdopted() {
      return hardwareEncoderFailed || failedLowerVariant.isPresent();
    }

    /**
     * Why playback ends when it did not start. The client plays the format that the refused
     * continuation before it gave up, so the client's declaration is not the reason (ADR 0100).
     */
    PlaybackSessionFailure whyPlaybackEndsAfter(@NonNull NotStarted cause) {
      if (cause
          instanceof NotStarted.Refused(CreateStreamSessionRejection.NoEligibleVideoFormat _)) {
        return failedContinuation.orElseGet(cause::failure);
      }

      return cause.failure();
    }

    @Override
    public StreamSessionRegistration registration() {
      return planned.registration();
    }

    @Override
    public PlayingChoice choice() {
      return planned.playsWhenCopying();
    }

    @Override
    public PlayingChoice encodeChoice() {
      return planned.playsWhenEncoding();
    }

    @Override
    public Optional<SoftwareContinuation> softwareContinuation() {
      return planned.softwareContinuation();
    }
  }

  /** Plays {@code streamSession}, whose copy ran short where {@code shortCopy} says, if it did. */
  @Builder(toBuilder = true)
  record Ready(
      @NonNull StreamSessionFacts streamSession,
      @NonNull Optional<ShortCopy> shortCopy,
      @NonNull PlayingChoice choice,
      @NonNull PlayingChoice encodeChoice,
      @NonNull Optional<SoftwareContinuation> softwareContinuation)
      implements CurrentFormatAttempt, StreamSessionRole {

    /** The {@code planned} format attempt once {@code streamSession} plays it. */
    static Ready playing(StreamSessionFacts streamSession, PlannedStreamSession planned) {
      return builder()
          .streamSession(streamSession)
          .shortCopy(Optional.empty())
          .choice(encodes(streamSession) ? planned.playsWhenEncoding() : planned.playsWhenCopying())
          .encodeChoice(planned.playsWhenEncoding())
          .softwareContinuation(planned.softwareContinuation())
          .build();
    }

    /** The stream session that a stream request started again, which plays {@code choice}. */
    static Ready startedAgain(@NonNull StreamSessionFacts streamSession, PlayingChoice choice) {
      return builder()
          .streamSession(streamSession)
          .shortCopy(Optional.empty())
          .choice(choice)
          .encodeChoice(choice)
          .softwareContinuation(Optional.empty())
          .build();
    }

    private static boolean encodes(StreamSessionFacts streamSession) {
      return switch (streamSession.delivery()) {
        case StreamSessionFacts.Hls(var decision, _) -> !decision.transcodeMode().copiesVideo();
        case StreamSessionFacts.DirectPlay _ -> false;
      };
    }

    @Override
    public StreamSessionRegistration registration() {
      return streamSession.registration();
    }

    Ready knowing(@NonNull Optional<ShortCopy> found) {
      return toBuilder().shortCopy(found).build();
    }

    boolean endedNormally() {
      return streamSession.normalEnd(shortCopy).isPresent();
    }

    // An earlier format change stays with its cause (ADR 0106), and a later encode keeps this one.
    Ready namingHdrNotKept() {
      if (choice.formatChange().isPresent()) {
        return this;
      }

      var named =
          new PlayingChoice(
              choice.playbackChoice(),
              Optional.of(PlaybackFormatChange.HDR_NOT_KEPT),
              streamSession.uploadBudgetCause());
      return toBuilder().choice(named).encodeChoice(named).build();
    }

    Ready withoutHdrNotKept() {
      return toBuilder()
          .choice(choice.withoutHdrNotKept())
          .encodeChoice(encodeChoice.withoutHdrNotKept())
          .build();
    }
  }

  /** Playback ended with {@code reason}, and {@code choice} is what played last. */
  record Failed(
      @NonNull StreamSessionRegistration registration,
      @NonNull PlaybackSessionFailure reason,
      @NonNull PlayingChoice choice)
      implements CurrentFormatAttempt {
    @Override
    public PlayingChoice encodeChoice() {
      return choice;
    }

    @Override
    public Optional<SoftwareContinuation> softwareContinuation() {
      return Optional.empty();
    }
  }
}
