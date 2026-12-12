package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.av1Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libsvtav1;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx265;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Encoder Inventory Tests")
class EncoderInventoryTest {

  @Test
  @DisplayName(
      "Should keep each offer's features when only one codec family must encode in software")
  void shouldKeepEachOffersFeaturesWhenOnlyOneCodecFamilyMustEncodeInSoftware() {
    var tenBit = libsvtav1().withWorkerFeatures(Set.of(VideoEncodeFeature.TEN_BIT));
    var burnIn = libsvtav1().withWorkerFeatures(Set.of(VideoEncodeFeature.BURN_IN_PGS));
    var inventory =
        new EncoderInventory(List.of(av1Nvenc(), libx264()), List.of(tenBit, burnIn, libx265()));

    var offers = inventory.offersFor("av1"::equals);

    assertThat(offers).containsExactly(libx264(), tenBit, burnIn);
    assertThatThrownBy(offers::clear).isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  @DisplayName(
      "Should retain immutable offers and family sets when the worker changes its encoders")
  void shouldRetainImmutableOffersAndFamilySetsWhenTheWorkerChangesItsEncoders() {
    var advertised = new ArrayList<>(List.of(av1Nvenc(), libx264()));
    var software = new ArrayList<>(List.of(libsvtav1(), libx265()));

    var inventory = new EncoderInventory(advertised, software);
    advertised.clear();
    software.clear();

    assertThat(inventory.advertised()).containsExactly(av1Nvenc(), libx264());
    assertThat(inventory.software()).containsExactly(libsvtav1(), libx265());
    assertThat(inventory.codecFamilies()).containsExactlyInAnyOrder("av1", "h264");
    assertThat(inventory.hardwareCodecFamilies()).containsExactly("av1");
    assertThatThrownBy(inventory.advertised()::clear)
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(inventory.software()::clear)
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(inventory.codecFamilies()::clear)
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(inventory.hardwareCodecFamilies()::clear)
        .isInstanceOf(UnsupportedOperationException.class);
  }
}
