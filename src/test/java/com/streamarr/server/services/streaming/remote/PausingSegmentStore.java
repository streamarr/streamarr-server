package com.streamarr.server.services.streaming.remote;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.ForwardingPreparedSegment;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StoredSegment;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A segment store that can hold one publication open at a chosen point, or leave every check of one
 * stream session's segments waiting, as a disk that stopped answering does.
 */
final class PausingSegmentStore implements SegmentStore {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final SegmentStore delegate;
  private final Runnable onLookForASegment;
  private final CountDownLatch paused = new CountDownLatch(1);
  private final CountDownLatch released = new CountDownLatch(1);
  private final AtomicReference<PublicationPause> nextPause = new AtomicReference<>();
  private final AtomicReference<UUID> unanswered = new AtomicReference<>();
  private final CompletableFuture<Void> firstWaitingCheck = new CompletableFuture<>();
  private final CountDownLatch answering = new CountDownLatch(1);

  enum PublicationPause {
    BEFORE_THE_SEGMENT_IS_READABLE,
    AFTER_THE_SEGMENT_IS_READABLE
  }

  PausingSegmentStore(SegmentStore delegate) {
    this(delegate, () -> {});
  }

  /**
   * As {@link #PausingSegmentStore(SegmentStore)}; runs the callback at each look for a segment.
   */
  PausingSegmentStore(SegmentStore delegate, Runnable onLookForASegment) {
    this.delegate = delegate;
    this.onLookForASegment = onLookForASegment;
  }

  void pauseNextPublication(PublicationPause pause) {
    nextPause.set(pause);
  }

  void awaitPausedPublication() throws InterruptedException {
    assertThat(paused.await(BOUND.toSeconds(), TimeUnit.SECONDS))
        .as("the upload reached its publication")
        .isTrue();
  }

  void releasePublication() {
    released.countDown();
  }

  /** Leaves every later check of the stream session's segments waiting. */
  void stopAnsweringFor(UUID sessionId) {
    unanswered.set(sessionId);
  }

  /** Completes once a check of that stream session's segments waits. */
  CompletableFuture<Void> firstWaitingCheck() {
    return firstWaitingCheck;
  }

  void answerEveryCheck() {
    answering.countDown();
  }

  @Override
  public Optional<StoredSegment> openSegment(
      StreamSessionRegistration registration, String segmentName) {
    onLookForASegment.run();
    return delegate.openSegment(registration, segmentName);
  }

  @Override
  public boolean segmentExists(StreamSessionRegistration registration, String segmentName) {
    if (registration.streamSessionId().equals(unanswered.get())) {
      awaitAnswer();
    }

    return delegate.segmentExists(registration, segmentName);
  }

  private void awaitAnswer() {
    firstWaitingCheck.complete(null);
    try {
      answering.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while a segment check waited for its answer", e);
    }
  }

  @Override
  public void acceptSegmentsOf(StreamSessionRegistration registration) {
    delegate.acceptSegmentsOf(registration);
  }

  @Override
  public PreparedSegment prepareSegment(
      StreamSessionRegistration registration, String segmentName) {
    var prepared = delegate.prepareSegment(registration, segmentName);
    var pause = nextPause.getAndSet(null);
    return new ForwardingPreparedSegment(prepared) {
      @Override
      public SegmentPublication publish() {
        holdAt(pause, PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);
        var publication = prepared.publish();
        holdAt(pause, PublicationPause.AFTER_THE_SEGMENT_IS_READABLE);
        return publication;
      }
    };
  }

  private void holdAt(PublicationPause pause, PublicationPause point) {
    if (pause != point) {
      return;
    }

    paused.countDown();
    try {
      if (!released.await(BOUND.toSeconds(), TimeUnit.SECONDS)) {
        throw new AssertionError("Timed out holding the segment publication");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while holding the segment publication", e);
    }
  }

  @Override
  public void deleteSegmentsOf(StreamSessionRegistration registration) {
    delegate.deleteSegmentsOf(registration);
  }
}
