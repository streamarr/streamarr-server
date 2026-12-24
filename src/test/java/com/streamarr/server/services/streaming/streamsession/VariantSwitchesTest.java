package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.Registrations.reg;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Variant Switches Tests")
class VariantSwitchesTest {

  private static final int STARTS = 20_000;
  private static final Duration BOUND = Duration.ofSeconds(10);

  // A client's failure report reads the played variant without the session mutex. A read that finds
  // none would blame the copy, which the playlist does not even list. Each first request arrives
  // while the other thread reads its start again and again.
  @Test
  @DisplayName(
      "Should always know a played variant when the first media request takes the place of the"
          + " variant started for the playlist")
  void shouldAlwaysKnowAPlayedVariantWhenTheFirstRequestReplacesTheOneStartedForThePlaylist()
      throws Exception {
    var starts = Stream.generate(VariantSwitchesTest::holding720p).limit(STARTS).toList();
    var firstRequest = aRequestFor480p();
    var startBeingRead = new AtomicInteger(-1);
    try (var reads =
            BoundedTask.start(() -> {
              var readsWithoutAVariant = 0L;
              for (var start : starts) {
                startBeingRead.incrementAndGet();
                readsWithoutAVariant += readsWithoutAVariantUntil480pPlays(start);
              }

              return readsWithoutAVariant;
            });
        var requests =
            BoundedTask.start(() -> {
              for (var start = 0; start < STARTS; start++) {
                awaitTheReadOf(start, startBeingRead);
                starts.get(start).requested(firstRequest);
              }
            })) {
      requests.await(BOUND);

      assertThat(reads.await(BOUND)).isZero();
    }
  }

  private static long readsWithoutAVariantUntil480pPlays(VariantSwitches start) {
    var without = 0L;
    var played = start.played();
    while (!played.equals(Optional.of("480p")) && !Thread.currentThread().isInterrupted()) {
      without += played.isEmpty() ? 1 : 0;
      Thread.yield();
      played = start.played();
    }

    return without;
  }

  private static void awaitTheReadOf(int start, AtomicInteger startBeingRead) {
    while (startBeingRead.get() < start && !Thread.currentThread().isInterrupted()) {
      Thread.yield();
    }
  }

  @Test
  @DisplayName(
      "Should know the variant started for the playlist as the played one when it gave up its place"
          + " for one that did not start")
  void shouldKnowTheStartedVariantAsPlayedWhenItGaveUpItsPlaceForOneThatDidNotStart() {
    var switches = holding720p();

    switches.vacatePlaylistPlace();

    assertThat(switches.played()).contains("720p");
  }

  private static VariantSwitches holding720p() {
    var switches = new VariantSwitches();
    switches.holdPlaylistPlace("720p");
    return switches;
  }

  private static SegmentRequest aRequestFor480p() {
    return SegmentRequest.builder()
        .registration(reg(UUID.randomUUID()))
        .variantLabel("480p")
        .segmentName("480p/segment0.m4s")
        .arrival(1)
        .build();
  }
}
