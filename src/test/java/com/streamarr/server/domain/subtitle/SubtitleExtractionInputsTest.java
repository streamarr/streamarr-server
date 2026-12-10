package com.streamarr.server.domain.subtitle;

import static com.streamarr.server.fixtures.SubtitleExtractionFixture.inFileTrack;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Subtitle extraction inputs")
class SubtitleExtractionInputsTest {

  private static final SourceFileSnapshot SNAPSHOT =
      new SourceFileSnapshot(4_200_000_000L, Instant.parse("2026-12-01T10:00:00.123456789Z"));
  private static final SubtitleExtractionTrack ENGLISH =
      inFileTrack(0, 2).languageTag(Optional.of("en")).build();
  private static final SubtitleExtractionTrack ARABIC =
      inFileTrack(1, 3).languageTag(Optional.of("ar")).rightToLeft(true).build();

  @Test
  @DisplayName("Should give the same digest of 64 hexadecimal digits when the inputs are equal")
  void shouldGiveTheSameDigestOf64HexadecimalDigitsWhenTheInputsAreEqual() {
    var digest = inputs(List.of(ENGLISH, ARABIC)).build().digest();

    var again = inputs(List.of(ENGLISH, ARABIC)).build().digest();

    assertThat(again).isEqualTo(digest).matches("[0-9a-f]{64}");
  }

  @Test
  @DisplayName("Should give the same digest when the tracks are listed in another order")
  void shouldGiveTheSameDigestWhenTheTracksAreListedInAnotherOrder() {
    var digest = inputs(List.of(ENGLISH, ARABIC)).build().digest();

    var reordered = inputs(List.of(ARABIC, ENGLISH)).build().digest();

    assertThat(reordered).isEqualTo(digest);
  }

  // Stored extractions hold the digests that inputs without a PGS track gave before PGS tracks
  // existed, so those media files are not extracted again.
  @Test
  @DisplayName(
      "Should keep the digest that a stored extraction holds when the inputs name no PGS track")
  void shouldKeepTheDigestThatAStoredExtractionHoldsWhenTheInputsNameNoPgsTrack() {
    var digest = inputs(List.of(ENGLISH, ARABIC)).build().digest();

    assertThat(digest)
        .isEqualTo("ebeea5eb046d8d4bdf813bf77bf945693a428d350cabdd0738bf8601b3bf173f");
  }

  @ParameterizedTest
  @MethodSource("changedInputs")
  @DisplayName("Should give another digest when any input changes")
  void shouldGiveAnotherDigestWhenAnyInputChanges(SubtitleExtractionInputs changed) {
    var digest = inputs(List.of(ENGLISH, ARABIC)).build().digest();

    assertThat(changed.digest()).isNotEqualTo(digest);
  }

  private static Stream<Named<SubtitleExtractionInputs>> changedInputs() {
    return Stream.of(
        Named.of(
            "the source size",
            inputs(List.of(ENGLISH, ARABIC))
                .snapshot(new SourceFileSnapshot(SNAPSHOT.size() + 1, SNAPSHOT.modifiedAt()))
                .build()),
        Named.of(
            "the modification time's seconds",
            inputs(List.of(ENGLISH, ARABIC))
                .snapshot(
                    new SourceFileSnapshot(SNAPSHOT.size(), SNAPSHOT.modifiedAt().plusSeconds(1)))
                .build()),
        Named.of(
            "the modification time's nanoseconds",
            inputs(List.of(ENGLISH, ARABIC))
                .snapshot(
                    new SourceFileSnapshot(SNAPSHOT.size(), SNAPSHOT.modifiedAt().plusNanos(1)))
                .build()),
        Named.of(
            "the extraction version",
            inputs(List.of(ENGLISH, ARABIC)).extractionVersion(2).build()),
        Named.of("a track left out", inputs(List.of(ENGLISH)).build()),
        Named.of(
            "a track's number",
            inputs(List.of(ENGLISH, ARABIC.toBuilder().trackNumber(5).build())).build()),
        Named.of(
            "a track's stream index",
            inputs(
                    List.of(
                        ENGLISH,
                        ARABIC.toBuilder().source(new SubtitleTrackSource.InFileStream(4)).build()))
                .build()),
        Named.of(
            "a subtitle file in place of a stream",
            inputs(
                    List.of(
                        ENGLISH,
                        ARABIC.toBuilder()
                            .source(
                                new SubtitleTrackSource.SubtitleFile(
                                    URI.create("file:///library/Movie/Movie.ar.srt")))
                            .build()))
                .build()),
        Named.of(
            "a video stream's captions in place of a stream of the same index",
            inputs(
                    List.of(
                        ENGLISH,
                        ARABIC.toBuilder()
                            .source(new SubtitleTrackSource.VideoStreamCaptions(3))
                            .build()))
                .build()),
        Named.of(
            "a PGS stream in place of a text stream of the same index",
            inputs(
                    List.of(
                        ENGLISH,
                        ARABIC.toBuilder()
                            .source(new SubtitleTrackSource.InFilePgsStream(3))
                            .build()))
                .build()),
        Named.of(
            "a track's language tag",
            inputs(List.of(ENGLISH, ARABIC.toBuilder().languageTag(Optional.of("he")).build()))
                .build()),
        Named.of(
            "a track without its language tag",
            inputs(List.of(ENGLISH, ARABIC.toBuilder().languageTag(Optional.empty()).build()))
                .build()),
        Named.of(
            "a track's right-to-left flag",
            inputs(List.of(ENGLISH, ARABIC.toBuilder().rightToLeft(false).build())).build()));
  }

  private static SubtitleExtractionInputs.SubtitleExtractionInputsBuilder inputs(
      List<SubtitleExtractionTrack> tracks) {
    return SubtitleExtractionInputs.builder()
        .snapshot(SNAPSHOT)
        .extractionVersion(1)
        .tracks(tracks);
  }
}
