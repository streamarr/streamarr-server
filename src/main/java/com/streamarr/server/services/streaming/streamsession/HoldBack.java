package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.TranscodeExecutor;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

/**
 * Holds back job attempts running far ahead of their viewers (ADR 0099). Each hold names when the
 * worker resumes, which later commands only move earlier, so a hold ends without another command.
 * JobAttemptPauser hands each session's leads in under its own monitor, which guards this state.
 */
@Slf4j
final class HoldBack {

  // A release that comes this much earlier than the one the worker holds is sent at once; a later
  // one waits until the worker releases the job attempt and its next segment holds it again.
  private static final Duration RELEASE_TOLERANCE = Duration.ofSeconds(1);
  private static final String HOLDS_METRIC = "streamarr.streaming.hold_backs";
  private static final String RELEASES_METRIC = "streamarr.streaming.hold_back_releases";

  private final TranscodeExecutor transcodeExecutor;
  private final StreamingProperties properties;
  private final Clock clock;
  private final Counter holdsStarted;
  private final Counter holdsEnded;
  private final Timer sends;
  private final Map<ExecutionTargetId, Map<UUID, Hold>> holds = new HashMap<>();

  HoldBack(
      @NonNull TranscodeExecutor transcodeExecutor,
      @NonNull StreamingProperties properties,
      @NonNull Clock clock,
      @NonNull MeterRegistry meterRegistry) {
    this.transcodeExecutor = transcodeExecutor;
    this.properties = properties;
    this.clock = clock;
    holdsStarted =
        Counter.builder(HOLDS_METRIC)
            .description("Job attempts held back that the worker did not still hold")
            .register(meterRegistry);
    holdsEnded =
        Counter.builder(RELEASES_METRIC)
            .description("Holds that a command released or that lapsed at their release time")
            .register(meterRegistry);
    sends = PauseCommand.HOLD_BACK.sendTimer(meterRegistry);
  }

  /**
   * The own media that a running job attempt has stored ahead of its viewer, and the longest media
   * segment from the one that it produces next to the end of the media.
   */
  @Builder
  record AttemptLead(
      @NonNull UUID attemptId,
      @NonNull ExecutionTargetId target,
      @NonNull Duration lead,
      @NonNull Duration longestSegmentAhead) {}

  private record Hold(StreamSessionRegistration registration, Instant releaseAt) {}

  /**
   * Decides the holds of the stream session's job attempts from their leads. A job attempt that has
   * no lead here, because nothing places its viewer, a player waits on it or it stopped, is
   * released.
   */
  void reconsider(
      @NonNull StreamSessionRegistration registration, @NonNull List<AttemptLead> leads) {
    var now = clock.instant();
    var targets = new HashSet<ExecutionTargetId>();
    holds.forEach((target, held) -> {
      if (held.values().stream().anyMatch(hold -> hold.registration().equals(registration))) {
        targets.add(target);
      }
    });
    leads.forEach(lead -> targets.add(lead.target()));
    for (var target : targets) {
      reconsider(target, registration, leads, now);
    }
  }

  /** The stream session ended, so none of its job attempts stays held. */
  void forget(@NonNull StreamSessionRegistration registration) {
    reconsider(registration, List.of());
  }

  private void reconsider(
      ExecutionTargetId target,
      StreamSessionRegistration registration,
      List<AttemptLead> leads,
      Instant now) {
    // A worker that received the command late still holds a job attempt past the release time the
    // server counts, so a change from the last command sent is sent, even one that only releases.
    var lastSent = holds.getOrDefault(target, Map.of());
    var sent = liveHolds(target, now);
    var next = new HashMap<UUID, Hold>();
    sent.forEach((attemptId, hold) -> {
      if (!hold.registration().equals(registration)) {
        next.put(attemptId, hold);
      }
    });
    leads.stream()
        .filter(lead -> lead.target().equals(target))
        .forEach(lead ->
            releaseAt(lead, Optional.ofNullable(sent.get(lead.attemptId())), now)
                .ifPresent(at -> next.put(lead.attemptId(), new Hold(registration, at))));
    var changed = !next.equals(lastSent);
    keep(target, next);
    if (!changed) {
      return;
    }

    countHolds(lastSent, sent, next);

    var withoutFreshHolds = withoutFreshHolds(next, sent, lastSent);
    if (withoutFreshHolds.size() < next.size()) {
      send(target, withoutFreshHolds, now);
    }

    send(target, next, now);
  }

  // A worker may still keep a hold that the server counts as past, and ignores a listing of a job
  // attempt whose hold ended at its release time until a command leaves it out. So a new hold of a
  // job attempt that the last command listed follows a command without it.
  private static Map<UUID, Hold> withoutFreshHolds(
      Map<UUID, Hold> next, Map<UUID, Hold> sent, Map<UUID, Hold> lastSent) {
    var without = new HashMap<>(next);
    without
        .keySet()
        .removeIf(attemptId -> !sent.containsKey(attemptId) && lastSent.containsKey(attemptId));
    return without;
  }

  // A hold continues while the worker still keeps it and the next command lists it; every other
  // listed job attempt starts a hold, and every other one that the last command listed ends one.
  private void countHolds(Map<UUID, Hold> lastSent, Map<UUID, Hold> sent, Map<UUID, Hold> next) {
    var continuing = next.keySet().stream().filter(sent::containsKey).count();
    holdsStarted.increment(next.size() - (double) continuing);
    holdsEnded.increment(lastSent.size() - (double) continuing);
  }

  // The holds that the worker still keeps: each ends at its release time without a command.
  private Map<UUID, Hold> liveHolds(ExecutionTargetId target, Instant now) {
    return holds.getOrDefault(target, Map.of()).entrySet().stream()
        .filter(entry -> entry.getValue().releaseAt().isAfter(now))
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  // A held job attempt stays held above the low-water mark, and another is held above the
  // high-water mark, until a viewer playing at real time reaches the low-water mark.
  private Optional<Instant> releaseAt(AttemptLead lead, Optional<Hold> sent, Instant now) {
    var lowWater = lowWater(lead);
    var mark = lowWater;
    if (sent.isEmpty()) {
      mark = lowWater.plus(properties.holdBackHighWater().minus(properties.holdBackLowWater()));
    }

    if (lead.lead().compareTo(mark) <= 0) {
      return Optional.empty();
    }

    var releaseAt = now.plus(lead.lead().minus(lowWater));
    var keptRelease =
        sent.map(Hold::releaseAt).filter(kept -> releaseAt.plus(RELEASE_TOLERANCE).isAfter(kept));
    if (keptRelease.isPresent()) {
      return keptRelease;
    }

    return Optional.of(releaseAt);
  }

  // A segment ahead that outlasts the target takes longer to produce at real time, so both marks
  // rise by the difference. That keeps the slack beyond what a resume needs, which absorbs a
  // command's delivery delay while a worker still holds the job attempt, for every segment length.
  private Duration lowWater(AttemptLead lead) {
    var longerThanTarget = lead.longestSegmentAhead().minus(properties.targetSegmentDuration());
    if (longerThanTarget.isPositive()) {
      return properties.holdBackLowWater().plus(longerThanTarget);
    }

    return properties.holdBackLowWater();
  }

  private void keep(ExecutionTargetId target, Map<UUID, Hold> next) {
    if (next.isEmpty()) {
      holds.remove(target);
      return;
    }

    holds.put(target, Map.copyOf(next));
  }

  private void send(ExecutionTargetId target, Map<UUID, Hold> next, Instant now) {
    log.debug("Holding back {} job attempts on {}", next.size(), target);
    var releaseAfter =
        next.entrySet().stream()
            .collect(
                Collectors.toMap(
                    Map.Entry::getKey,
                    entry -> Duration.between(now, entry.getValue().releaseAt())));
    sends.record(() -> transcodeExecutor.holdBack(target, releaseAfter));
  }
}
