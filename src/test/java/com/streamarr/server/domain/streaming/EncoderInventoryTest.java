package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.av1Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.h264Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libsvtav1;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx265;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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

  @Test
  @DisplayName(
      "Should prefer the hardware offer of the decision's codec family when a software offer is"
          + " listed first")
  void shouldPreferTheHardwareOfferOfTheDecisionsCodecFamilyWhenASoftwareOfferIsListedFirst() {
    var inventory = new EncoderInventory(List.of(libx265(), libx264(), h264Nvenc()), List.of());

    assertThat(inventory.preferredFor(fullTranscodeDecision("h264"))).contains(h264Nvenc());
  }

  @Test
  @DisplayName(
      "Should prefer a software offer that lists every needed feature when the hardware offer"
          + " lacks one")
  void shouldPreferASoftwareOfferThatListsEveryNeededFeatureWhenTheHardwareOfferLacksOne() {
    var tenBit = libsvtav1().withWorkerFeatures(Set.of(VideoEncodeFeature.TEN_BIT));
    var inventory = new EncoderInventory(List.of(av1Nvenc(), tenBit), List.of());
    var decision =
        fullTranscodeDecision("av1").toBuilder().videoEncodeFormat(EncodeFormat.SDR_10_BIT).build();

    assertThat(inventory.preferredFor(decision)).contains(tenBit);
  }

  @Test
  @DisplayName("Should take only a software offer when the decision encodes in software")
  void shouldTakeOnlyASoftwareOfferWhenTheDecisionEncodesInSoftware() {
    var inventory = new EncoderInventory(List.of(av1Nvenc()), List.of(libsvtav1()));
    var decision =
        fullTranscodeDecision("av1").toBuilder()
            .encodeCodecProfile(Optional.of(EncodeCodecProfile.AV1_MAIN))
            .softwareEncoder(true)
            .build();

    assertThat(inventory.preferredFor(decision)).contains(libsvtav1());
  }

  @Test
  @DisplayName("Should offer no encoder when no offer encodes the decision's codec family")
  void shouldOfferNoEncoderWhenNoOfferEncodesTheDecisionsCodecFamily() {
    var inventory = new EncoderInventory(List.of(libx264(), av1Nvenc()), List.of(libx265()));

    assertThat(inventory.preferredFor(fullTranscodeDecision("hevc"))).isEmpty();
  }
}
