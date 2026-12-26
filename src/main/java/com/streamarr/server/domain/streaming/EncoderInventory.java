package com.streamarr.server.domain.streaming;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * Worker-verified encoders, including each offer's own features. A worker may advertise hardware
 * for a codec family and still run a software continuation on its software encoder (ADR 0100).
 */
public record EncoderInventory(
    @NonNull List<WorkerVerifiedEncoder> advertised,
    @NonNull List<WorkerVerifiedEncoder> software) {

  public enum Scope {
    VERIFIED,
    FREE_NOW,
    MAKES_ROOM
  }

  public EncoderInventory {
    advertised = List.copyOf(advertised);
    software = List.copyOf(software);
  }

  /** This inventory without each offer that equals one of these. */
  public EncoderInventory without(@NonNull Collection<WorkerVerifiedEncoder> offers) {
    return new EncoderInventory(
        advertised.stream().filter(offer -> !offers.contains(offer)).toList(),
        software.stream().filter(offer -> !offers.contains(offer)).toList());
  }

  public boolean isEmpty() {
    return advertised.isEmpty() && software.isEmpty();
  }

  public Set<String> codecFamilies() {
    return advertised.stream()
        .map(encoder -> encoder.backend().codecFamily())
        .collect(Collectors.toUnmodifiableSet());
  }

  public Set<String> hardwareCodecFamilies() {
    return advertised.stream()
        .map(WorkerVerifiedEncoder::backend)
        .filter(backend -> backend.kind() == EncoderBackend.Kind.HARDWARE)
        .map(EncoderBackend::codecFamily)
        .collect(Collectors.toUnmodifiableSet());
  }

  /**
   * The offer of this inventory that a new variant of {@code decision} runs. A software encode runs
   * only on a software offer (ADR 0100).
   */
  public Optional<WorkerVerifiedEncoder> preferredFor(@NonNull TranscodeDecision decision) {
    return preferredAmong(offersFor(_ -> decision.softwareEncoder()), decision);
  }

  /**
   * The offer that a new variant of {@code decision} runs: one of its codec family that lists every
   * feature its output needs, a hardware encoder backend first (ADR 0009).
   */
  public static Optional<WorkerVerifiedEncoder> preferredAmong(
      @NonNull List<WorkerVerifiedEncoder> offers, @NonNull TranscodeDecision decision) {
    var needed = decision.videoEncodeFeatures();
    return offers.stream()
        .filter(encoder -> encoder.backend().codecFamily().equals(decision.videoCodecFamily()))
        .filter(encoder -> encoder.encodeFeatures().containsAll(needed))
        .sorted(
            Comparator.comparing(
                encoder -> encoder.backend().kind() != EncoderBackend.Kind.HARDWARE))
        .findFirst();
  }

  /** A family that must encode in software can use only the features of its software offers. */
  public List<WorkerVerifiedEncoder> offersFor(@NonNull Predicate<String> requiresSoftware) {
    return Stream.concat(
            advertised.stream()
                .filter(encoder -> !requiresSoftware.test(encoder.backend().codecFamily())),
            software.stream()
                .filter(encoder -> requiresSoftware.test(encoder.backend().codecFamily())))
        .toList();
  }
}
