package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.WorkerEncoders.encodesVideo;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;

import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.exceptions.NoFreeJobSlotException;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
final class WorkerPlacement {
  private final LiveWorkerConnectionRegistry registry;
  private final JobAttempts jobAttempts;

  Optional<JobDispatch.Dispatched> dispatch(
      StreamSessionJob streamSessionJob, @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    var candidates =
        preferredWorkersFirst(
                registry.all().stream()
                    .filter(connection -> connection.encoders.matchesPin(pinnedEncoder)),
                streamSessionJob.job().getDecision())
            .toList();
    var refusals = EnumSet.noneOf(StartRefusal.class);
    var attempt = streamSessionJob;
    for (var connection : candidates) {
      switch (tryDispatchUnlessDisconnected(connection, attempt, pinnedEncoder)) {
        case JobDispatch.Dispatched accepted -> {
          return Optional.of(accepted);
        }
        case JobDispatch.Refused(var reason) when reason == StartRefusal.ALREADY_ASSIGNED -> {
          return Optional.empty();
        }
        case JobDispatch.Refused(var reason) -> {
          refusals.add(reason);
          attempt = attemptAfter(reason, attempt);
        }
      }
    }

    // Every worker that could run the job runs its last one, so the start lacks capacity.
    refusals.remove(StartRefusal.INCOMPATIBLE);
    if (refusals.equals(EnumSet.of(StartRefusal.NO_FREE_JOB_SLOT))) {
      throw new NoFreeJobSlotException();
    }

    return Optional.empty();
  }

  // A worker that may have received the start keeps that id to itself, so none of its events counts
  // for the next worker's job attempt (ADR 0069).
  private static StreamSessionJob attemptAfter(StartRefusal reason, StreamSessionJob refused) {
    if (reason != StartRefusal.SEND_FAILED) {
      return refused;
    }

    var job = refused.job().toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    return refused.toBuilder().job(job).build();
  }

  JobDispatch dispatchTo(
      ExecutionTargetId target,
      StreamSessionJob streamSessionJob,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    return registry.all().stream()
        .filter(connection -> connection.executionTargetId().equals(target))
        .filter(connection -> connection.encoders.matchesPin(pinnedEncoder))
        .findFirst()
        .map(connection ->
            tryDispatchUnlessDisconnected(connection, streamSessionJob, pinnedEncoder))
        .orElseGet(() -> new JobDispatch.Refused(StartRefusal.INCOMPATIBLE));
  }

  // The drain takes no registration monitor and can miss a start still inside its send.
  // Recheck this exact registration and release only its attempt if it lost membership.
  private JobDispatch tryDispatchUnlessDisconnected(
      WorkerConnection connection,
      StreamSessionJob streamSessionJob,
      Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    var dispatched = connection.tryDispatch(streamSessionJob, pinnedEncoder);
    if (dispatched instanceof JobDispatch.Refused || registry.isCurrent(connection)) {
      return dispatched;
    }

    jobAttempts
        .activeAttempt(connection, fromProto(streamSessionJob.job().getJobAttemptId()))
        .ifPresent(jobAttempts::releaseJobAttempt);
    return new JobDispatch.Refused(StartRefusal.SEND_FAILED);
  }

  Set<ExecutionTargetId> eligibleWorkers(
      UUID sourceNamespaceId,
      TranscodeDecision decision,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    var eligible = eligibleConnections(sourceNamespaceId, decision, pinnedEncoder);
    return executionTargets(
        pinnedEncoder.isPresent() ? eligible : preferredWorkersFirst(eligible, decision));
  }

  private Stream<WorkerConnection> eligibleConnections(
      UUID sourceNamespaceId,
      TranscodeDecision decision,
      Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    var candidates = connectionsFor(sourceNamespaceId);
    // Legacy queries check the full pin even for a non-encode. Dispatch only prefilters those
    // jobs by pin identity and sends them without an encoder.
    if (pinnedEncoder.isPresent() && !encodesVideo(decision)) {
      candidates =
          candidates.filter(
              connection -> connection.encoders.choose(decision, pinnedEncoder).isPresent());
    }

    return candidates.filter(connection -> connection.match(decision, pinnedEncoder).isPresent());
  }

  private Stream<WorkerConnection> connectionsFor(UUID sourceNamespaceId) {
    var sourceNamespace = toProto(sourceNamespaceId);
    return registry.all().stream()
        .filter(connection -> connection.canAccessSourceNamespace(sourceNamespace));
  }

  private static Set<ExecutionTargetId> executionTargets(
      Stream<WorkerConnection> eligibleConnections) {
    return eligibleConnections
        .map(WorkerConnection::executionTargetId)
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  // A hardware encoder's worker takes each variant first, a software one only when no such worker
  // has a free slot (ADR 0009), and after a hardware failure the failed worker goes first (ADR
  // 0100). Each encoder is read once, as a start report can withdraw it mid-sort.
  private static Stream<WorkerConnection> preferredWorkersFirst(
      Stream<WorkerConnection> connections, TranscodeDecision decision) {
    var byPreference =
        connections.collect(
            Collectors.partitioningBy(connection -> connection.encoders.comesFirstFor(decision)));
    return Stream.concat(byPreference.get(true).stream(), byPreference.get(false).stream());
  }

  boolean hasConnectedWorker(UUID sourceNamespaceId) {
    return connectionsFor(sourceNamespaceId).findAny().isPresent();
  }

  List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker(UUID sourceNamespaceId) {
    var sourceNamespace = toProto(sourceNamespaceId);
    return registry.all().stream()
        .filter(entry -> entry.canAccessSourceNamespace(sourceNamespace))
        .map(entry ->
            new WorkerVerifiedCodecFamilies(
                entry.registeredWorkerId, entry.verifiedVideoCodecFamilies()))
        .toList();
  }

  List<WorkerVideoCopySupport> videoCopySupportByWorker(UUID sourceNamespaceId) {
    return connectionsFor(sourceNamespaceId).map(WorkerConnection::videoCopySupport).toList();
  }

  // A session delivers audio renditions when any connected worker of its source lists them, busy or
  // not (ADR 0043).
  boolean deliversAudioRenditions(UUID sourceNamespaceId) {
    return connectionsFor(sourceNamespaceId).anyMatch(WorkerConnection::deliversAudioRenditions);
  }

  EncoderInventory encoders(UUID sourceNamespaceId, @NonNull EncoderInventory.Scope scope) {
    return encoders(connectionsFor(sourceNamespaceId), scope);
  }

  // Only a worker that could run the decision's job attempt, whatever its pin, counts, in the order
  // that unpinned placement tries such workers.
  EncoderInventory encoders(
      UUID sourceNamespaceId,
      @NonNull EncoderInventory.Scope scope,
      @NonNull TranscodeDecision decision) {
    var eligible = eligibleConnections(sourceNamespaceId, decision, Optional.empty());
    return encoders(preferredWorkersFirst(eligible, decision), scope);
  }

  private static EncoderInventory encoders(
      Stream<WorkerConnection> connections, EncoderInventory.Scope scope) {
    var advertised = new ArrayList<WorkerVerifiedEncoder>();
    var software = new ArrayList<WorkerVerifiedEncoder>();
    connections
        .filter(connection -> isIn(scope, connection))
        .forEach(connection -> connection.encoders.addToInventory(advertised, software));
    return new EncoderInventory(advertised, software);
  }

  private static boolean isIn(EncoderInventory.Scope scope, WorkerConnection connection) {
    return switch (scope) {
      case VERIFIED -> true;
      case FREE_NOW -> connection.availableSlots() > 0;
      case MAKES_ROOM -> connection.choosesPausesAndMakesRoom;
    };
  }

  int availableSlots(UUID sourceNamespaceId) {
    return connectionsFor(sourceNamespaceId).mapToInt(WorkerConnection::availableSlots).sum();
  }

  int availableSlots(
      UUID sourceNamespaceId,
      TranscodeDecision decision,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    var eligible = eligibleConnections(sourceNamespaceId, decision, pinnedEncoder);
    if (pinnedEncoder.isEmpty() && RemoteVideoCopyRequirements.copiesVideo(decision)) {
      return eligible.findAny().isPresent() ? ConnectedWorkers.UNBOUNDED_SLOTS : 0;
    }

    return eligible.mapToInt(WorkerConnection::availableSlots).sum();
  }

  /**
   * Replaces the encoders that a worker offers, as the worker reports when a hardware encoder fails
   * or passes its check again. A change that lists one codec family twice, or that names an ended
   * worker session, changes nothing.
   */
  boolean changeVideoEncoders(UUID workerId, UUID workerSessionId, VideoEncodersChanged changed) {
    var encoders = changed.getVideoEncodersList();
    if (listsOneCodecFamilyTwice(encoders)) {
      return false;
    }

    var current = registry.currentConnection(workerId, workerSessionId);
    current.ifPresent(connection -> connection.replaceVideoEncoders(encoders));
    return current.isPresent();
  }

  static boolean listsOneCodecFamilyTwice(List<WorkerVerifiedVideoEncoder> encoders) {
    return encoders.stream()
            .map(encoder -> encoder.getBackend().getCodecFamilyValue())
            .distinct()
            .count()
        < encoders.size();
  }
}
