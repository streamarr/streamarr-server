package com.streamarr.server.services.streaming.playlist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.StreamSession;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Segment Names Tests")
class SegmentNamesTest {

  @Test
  @DisplayName(
      "Should store a segment at the top of the stream session when its variant is the default")
  void shouldStoreASegmentAtTheTopOfTheStreamSessionWhenItsVariantIsTheDefault() {
    assertThat(SegmentNames.storedSegmentName(StreamSession.defaultVariant(), "init.mp4"))
        .isEqualTo("init.mp4");
    assertThat(SegmentNames.storedSegmentName(StreamSession.defaultVariant(), "segment3.m4s"))
        .isEqualTo("segment3.m4s");
  }

  @Test
  @DisplayName(
      "Should store a segment under its variant's label when the variant is not the default")
  void shouldStoreASegmentUnderItsVariantsLabelWhenTheVariantIsNotTheDefault() {
    assertThat(SegmentNames.storedSegmentName("720p", "init.mp4")).isEqualTo("720p/init.mp4");
    assertThat(SegmentNames.storedSegmentName("720p", "segment3.m4s"))
        .isEqualTo("720p/segment3.m4s");
  }

  // Every job of a stream session names a track by its source stream index (#1025).
  @Test
  @DisplayName(
      "Should store an audio rendition's segment under its stream index in the variant's naming"
          + " scheme when the segment belongs to a rendition")
  void shouldStoreARenditionsSegmentUnderItsStreamIndexWhenTheSegmentBelongsToARendition() {
    var mediaSegment = SegmentNames.storedAudioRenditionSegmentName(2, "segment3.m4s");

    assertThat(SegmentNames.storedAudioRenditionSegmentName(2, "init.mp4"))
        .isEqualTo("audio/2/init.mp4");
    assertThat(mediaSegment).isEqualTo("audio/2/segment3.m4s");
    assertThat(SegmentNames.indexOf(mediaSegment)).hasValue(3);
  }

  @Test
  @DisplayName("Should parse the timeline index when the name is a canonical media segment")
  void shouldParseTimelineIndexWhenNameIsCanonicalMediaSegment() {
    assertThat(SegmentNames.indexOf("segment5.m4s")).hasValue(5);
    assertThat(SegmentNames.indexOf("segment0.m4s")).hasValue(0);
    assertThat(SegmentNames.indexOf("720p/segment12.m4s")).hasValue(12);
  }

  @Test
  @DisplayName("Should carry no index when the name is an init segment")
  void shouldCarryNoIndexWhenNameIsInitSegment() {
    // Empty rather than zero: each caller must resolve init.mp4 against its own run, since
    // defaulting to segment 0 relocates a mid-timeline producer to the top of the file.
    assertThat(SegmentNames.indexOf("init.mp4")).isEmpty();
    assertThat(SegmentNames.indexOf("720p/init.mp4")).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "segment5.ts",
        "foo.m4s",
        "notasegment5.m4s",
        "segment5.mp4",
        "segment.m4s",
        "segment5",
        "init.m4s"
      })
  @DisplayName("Should carry no index when the name matches no naming scheme")
  void shouldCarryNoIndexWhenNameMatchesNoNamingScheme(String name) {
    assertThat(SegmentNames.indexOf(name)).isEmpty();
  }

  @Test
  @DisplayName("Should carry no index when the index overflows the naming scheme")
  void shouldCarryNoIndexWhenIndexOverflowsTheNamingScheme() {
    assertThat(SegmentNames.indexOf("segment99999999999999999999.m4s")).isEmpty();
    assertThat(SegmentNames.indexOf("segment9999999999.m4s")).isEmpty();
  }

  @Test
  @DisplayName("Should compute the sibling name when the name carries an index")
  void shouldComputeSiblingNameWhenNameCarriesAnIndex() {
    assertThat(SegmentNames.siblingName("segment7.m4s", 3)).isEqualTo("segment3.m4s");
    assertThat(SegmentNames.siblingName("720p/segment7.m4s", 3)).isEqualTo("720p/segment3.m4s");
  }

  @Test
  @DisplayName("Should compute the sibling media segment when the name is an init segment")
  void shouldComputeSiblingMediaSegmentWhenNameIsInitSegment() {
    assertThat(SegmentNames.siblingName("init.mp4", 4)).isEqualTo("segment4.m4s");
    assertThat(SegmentNames.siblingName("720p/init.mp4", 4)).isEqualTo("720p/segment4.m4s");
  }

  @Test
  @DisplayName("Should recognize init segments when the basename is exactly init.mp4")
  void shouldRecognizeInitSegmentsWhenBasenameIsExactlyInitMp4() {
    assertThat(SegmentNames.isInitSegment("init.mp4")).isTrue();
    assertThat(SegmentNames.isInitSegment("720p/init.mp4")).isTrue();
    assertThat(SegmentNames.isInitSegment("segment3.m4s")).isFalse();
    assertThat(SegmentNames.isInitSegment("notinit.mp4")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"segment3.m4s", "720p/segment3.m4s", "init.mp4", "720p/init.mp4"})
  @DisplayName("Should match the naming scheme when the name is a media or initialization segment")
  void shouldMatchNamingSchemeWhenNameIsMediaOrInitializationSegment(String name) {
    assertThat(SegmentNames.matchesNamingScheme(name)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"segment7.ts", "foo.m4s", "notinit.mp4", "segment5.mp4", "init.m4s"})
  @DisplayName("Should match no naming scheme when the name is neither kind of segment")
  void shouldMatchNoNamingSchemeWhenNameIsNeitherKindOfSegment(String name) {
    assertThat(SegmentNames.matchesNamingScheme(name)).isFalse();
  }

  @Test
  @DisplayName("Should recognize fMP4 extensions when a name ends in m4s or mp4")
  void shouldRecognizeFmp4ExtensionsWhenNameEndsInM4sOrMp4() {
    assertThat(SegmentNames.hasFmp4Extension("segment3.m4s")).isTrue();
    assertThat(SegmentNames.hasFmp4Extension("init.mp4")).isTrue();
    assertThat(SegmentNames.hasFmp4Extension("segment3.ts")).isFalse();
    assertThat(SegmentNames.hasFmp4Extension("segment3.m4s.part")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"segment7.ts", "foo.m4s", "notinit.mp4", "segment5.mp4"})
  @DisplayName("Should throw when a sibling is requested for a name matching no naming scheme")
  void shouldThrowWhenSiblingRequestedForNameMatchingNoNamingScheme(String name) {
    assertThatThrownBy(() -> SegmentNames.siblingName(name, 3))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(name);
  }
}
