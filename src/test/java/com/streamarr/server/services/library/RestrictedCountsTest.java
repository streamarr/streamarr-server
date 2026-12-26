package com.streamarr.server.services.library;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.AlphabetLetter;
import com.streamarr.server.domain.LibraryMetadata;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.visibility.CertifiedItemCount;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.RatingCeiling;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Restricted Counts Tests")
class RestrictedCountsTest {

  private static final UUID LIBRARY = UUID.randomUUID();
  private static final ContentVisibilityPolicy UP_TO_TEN = new RatingCeiling(10, "US");

  @Test
  @DisplayName("Should add up the visible items of one letter when their ratings differ")
  void shouldAddUpVisibleItemsOfOneLetterWhenTheirRatingsDiffer() {
    var counts =
        new RestrictedCounts(
            LIBRARY,
            UP_TO_TEN,
            List.of(
                counted(AlphabetLetter.B, "G", 1),
                counted(AlphabetLetter.A, "PG", 2),
                counted(AlphabetLetter.A, "G", 3),
                counted(AlphabetLetter.A, "R", 4)));

    assertThat(counts.visible().alphabetIndex())
        .extracting(LibraryMetadata::getLetter, LibraryMetadata::getItemCount)
        .containsExactly(tuple(AlphabetLetter.A, 5), tuple(AlphabetLetter.B, 1));
  }

  @Test
  @DisplayName("Should reject a missing part when counts are made or compared")
  void shouldRejectMissingPartWhenCountsAreMadeOrCompared() {
    var counts = new RestrictedCounts(LIBRARY, UP_TO_TEN, List.of());
    List<CertifiedItemCount> none = List.of();
    List<ContentRating> unrated = List.of();

    assertThatThrownBy(() -> new RestrictedCounts(null, UP_TO_TEN, none))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new RestrictedCounts(LIBRARY, null, none))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new RestrictedCounts(LIBRARY, UP_TO_TEN, null))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> counts.showsTheSameAs(null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new WatchedCounts.Notice(null))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new CertifiedItemCount(null, unrated, 1))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new CertifiedItemCount(AlphabetLetter.A, null, 1))
        .isInstanceOf(NullPointerException.class);
  }

  private static CertifiedItemCount counted(AlphabetLetter letter, String usRating, int items) {
    return new CertifiedItemCount(
        letter, List.of(new ContentRating("MPAA", usRating, "US")), items);
  }
}
