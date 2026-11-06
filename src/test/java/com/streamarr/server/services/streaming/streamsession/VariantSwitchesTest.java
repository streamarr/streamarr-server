package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.Registrations.reg;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.SegmentRequest;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Variant Switches Tests")
class VariantSwitchesTest {

  private static final int READS = 20_000;

  // A client's failure report reads the played variant without the session mutex. A read that finds
  // none would blame the copy, which the playlist does not even list.
  @RepeatedTest(20)
  @DisplayName(
      "Should always know a played variant when the first media request takes the place of the"
          + " variant started for the playlist")
  void shouldAlwaysKnowAPlayedVariantWhenTheFirstRequestReplacesTheOneStartedForThePlaylist()
      throws Exception {
    var starts = IntStream.range(0, READS).mapToObj(_ -> holding720p()).toList();
    var firstRequest = aRequestFor480p();
    var together = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var played =
          threads.submit(() -> {
            together.await();
            return starts.stream().map(VariantSwitches::played).toList();
          });
      threads.submit(() -> {
        together.await();
        starts.forEach(switches -> switches.requested(firstRequest));
        return null;
      });

      assertThat(played.get()).allSatisfy(variant -> assertThat(variant).isPresent());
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
