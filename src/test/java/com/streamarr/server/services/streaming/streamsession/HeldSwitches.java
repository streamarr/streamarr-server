package com.streamarr.server.services.streaming.streamsession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Variant switches that stay open until the test ends. While its switch is open, the 480p of a
 * stream session is its left variant, which the server can stop for another stream session.
 */
final class HeldSwitches {

  private final List<HeldSwitch> switches = new ArrayList<>();

  /**
   * The player plays 480p, then asks for 1080p. That request finds no segment, so both variants run
   * and 480p is the left one.
   */
  HeldSwitch switchTo1080p(StreamSessionServiceRig rig, StreamSession session) {
    rig.upload(session, "480p", "480p/segment0.m4s");
    assertThat(rig.coordinator().deliver(session.getRegistration(), "480p", "480p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    var switching = new HeldSwitch(rig, session);
    switches.add(switching);
    switching.awaitTheMiss();
    assertThat(switching.runningVariants()).containsExactly("480p", "1080p");
    return switching;
  }

  /** Finishes every switch, also when one of them cannot finish. Call it after each test. */
  void finish() {
    assertSoftly(softly ->
        switches.forEach(held -> softly.assertThatCode(held::finish).doesNotThrowAnyException()));
  }

  // Holds the request for 1080p right after it finds no segment. It holds no session mutex there,
  // so a stop can always take that mutex.
  static final class HeldSwitch {

    private final StreamSessionServiceRig rig;
    final StreamSession session;
    private final CountDownLatch missed = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final CompletableFuture<SegmentDelivery> delivery;

    private HeldSwitch(StreamSessionServiceRig rig, StreamSession session) {
      this.rig = rig;
      this.session = session;
      rig.segmentStore().afterNextMiss(this::hold);
      delivery =
          CompletableFuture.supplyAsync(
              () ->
                  rig.coordinator()
                      .deliver(session.getRegistration(), "1080p", "1080p/segment1.m4s"),
              Thread::startVirtualThread);
    }

    private void hold() {
      missed.countDown();
      awaitWithinBound(release);
    }

    private void awaitTheMiss() {
      awaitWithinBound(missed);
    }

    List<String> runningVariants() {
      return Stream.of("480p", "1080p")
          .filter(label -> rig.transcodeExecutor().isRunning(session.getRegistration(), label))
          .toList();
    }

    private void finish() {
      try {
        rig.upload(session, "1080p", "1080p/segment1.m4s");
      } finally {
        release.countDown();
      }

      assertThat(delivery)
          .succeedsWithin(Duration.ofSeconds(5))
          .isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  private static void awaitWithinBound(CountDownLatch latch) {
    try {
      assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while a segment request was held", e);
    }
  }
}
