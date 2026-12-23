package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.playbacksession.PlannedStreamSession.BudgetUse;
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

  /** The software encode that it continues. A track switch keeps it while it plays (ADR 0100). */
  Optional<SoftwareContinuation> softwareContinuation();

  /** What a snapshot shows of it. */
  PlaybackFormatAttempt shown();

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
      boolean hardwareEncoderFailed)
      implements CurrentFormatAttempt {

    public Pending {
      if (failedContinuation.isPresent() && !recoversFromAFailedEncode(planned, cause)) {
        throw new IllegalArgumentException(
            "Only a counted recovery from a failed encode can follow a failed continuation");
      }
    }

    private static boolean recoversFromAFailedEncode(
        PlannedStreamSession planned, Optional<DecisionReason> cause) {
      return cause.equals(Optional.of(DecisionReason.ENCODE_FAILED))
          && planned.budgetUse() == BudgetUse.SPENDS_A_FORMAT_ATTEMPT;
    }

    static Pending of(PlannedStreamSession planned, Optional<DecisionReason> cause) {
      return builder().planned(planned).cause(cause).failedContinuation(Optional.empty()).build();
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

    @Override
    public PlaybackFormatAttempt shown() {
      return new PlaybackFormatAttempt.Pending(registration());
    }
  }

  @Builder(toBuilder = true)
  record Ready(
      @NonNull StreamSession session,
      @NonNull PlayingChoice choice,
      @NonNull PlayingChoice encodeChoice,
      @NonNull Optional<SoftwareContinuation> softwareContinuation)
      implements CurrentFormatAttempt {

    /** The {@code planned} format attempt once {@code session} plays it. */
    static Ready playing(StreamSession session, PlannedStreamSession planned) {
      return builder()
          .session(session)
          .choice(encodes(session) ? planned.playsWhenEncoding() : planned.playsWhenCopying())
          .encodeChoice(planned.playsWhenEncoding())
          .softwareContinuation(planned.softwareContinuation())
          .build();
    }

    // A direct-play stream session sends the source as it is and holds no transcode decision.
    private static boolean encodes(StreamSession session) {
      return session.getDelivery() == StreamDelivery.HLS
          && !session.getTranscodeDecision().transcodeMode().copiesVideo();
    }

    @Override
    public StreamSessionRegistration registration() {
      return session.getRegistration();
    }

    @Override
    public PlaybackFormatAttempt shown() {
      return new PlaybackFormatAttempt.Ready(session);
    }

    // The format change stays until the playback session ends (ADR 0106), so a later encode keeps
    // it even where it plays PQ or HLG again.
    Ready namingHdrNotKept() {
      if (choice.formatChange().isPresent()) {
        return this;
      }

      var named =
          new PlayingChoice(
              choice.playbackChoice(), Optional.of(PlaybackFormatChange.HDR_NOT_KEPT));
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

    @Override
    public PlaybackFormatAttempt shown() {
      return new PlaybackFormatAttempt.Failed(registration, reason);
    }
  }
}
