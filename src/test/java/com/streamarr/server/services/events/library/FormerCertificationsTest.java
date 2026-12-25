package com.streamarr.server.services.events.library;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;

import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Movie;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Library events with former certifications")
class FormerCertificationsTest {

  private static final UUID ID = UUID.randomUUID();
  private static final MediaType KIND = MediaType.MOVIE;
  private static final ContentRating PG = new ContentRating("MPAA", "PG", "US");
  private static final List<ContentRating> FORMER = List.of(PG);
  private static final Movie MOVIE =
      Movie.builder().id(ID).title("Movie").library(Library.builder().id(ID).build()).build();

  @ParameterizedTest
  @MethodSource("events")
  @DisplayName("Should keep its certifications when the caller later changes the given list")
  void shouldKeepItsCertificationsWhenCallerLaterChangesGivenList(
      Function<List<ContentRating>, List<ContentRating>> certificationsOfEvent) {
    var given = new ArrayList<>(FORMER);

    var kept = certificationsOfEvent.apply(given);
    given.clear();

    assertThat(kept).containsExactly(PG);
  }

  private static Stream<Arguments> events() {
    return Stream.of(
        event(
            "updated",
            former ->
                LibraryItemUpdatedEvent.forEveryProfile(MOVIE, KIND, former)
                    .formerCertifications()),
        event(
            "removed",
            former -> LibraryItemRemovedEvent.of(MOVIE, KIND, former).formerCertifications()),
        event(
            "recently added",
            former -> new RecentlyAddedMediaChangedEvent(ID, ID, former).formerCertifications()));
  }

  private static Arguments event(
      String name, Function<List<ContentRating>, List<ContentRating>> certificationsOfEvent) {
    return argumentSet(name, certificationsOfEvent);
  }

  @ParameterizedTest
  @MethodSource("incompleteEvents")
  @DisplayName("Should refuse an event when a required part is missing")
  void shouldRefuseEventWhenRequiredPartIsMissing(String part, ThrowingCallable create) {
    assertThatThrownBy(create)
        .isInstanceOf(NullPointerException.class)
        .hasMessageStartingWith(part + " ");
  }

  private static Stream<Arguments> incompleteEvents() {
    return Stream.of(
        without("item", () -> LibraryItemUpdatedEvent.forEveryProfile(null, KIND, FORMER)),
        without("kind", () -> LibraryItemUpdatedEvent.forEveryProfile(MOVIE, null, FORMER)),
        without(
            "formerCertifications",
            () -> LibraryItemUpdatedEvent.forEveryProfile(MOVIE, KIND, null)),
        without("audience", () -> new LibraryItemUpdatedEvent(ID, ID, KIND, null, FORMER)),
        without("item", () -> LibraryItemRemovedEvent.of(null, KIND, FORMER)),
        without("kind", () -> LibraryItemRemovedEvent.of(MOVIE, null, FORMER)),
        without("formerCertifications", () -> LibraryItemRemovedEvent.of(MOVIE, KIND, null)),
        without("libraryId", () -> new LibraryItemRemovedEvent(null, ID, KIND, FORMER)),
        without("itemId", () -> new LibraryItemRemovedEvent(ID, null, KIND, FORMER)),
        without("kind", () -> new LibraryItemRemovedEvent(ID, ID, null, FORMER)),
        without("libraryId", () -> new RecentlyAddedMediaChangedEvent(null, ID, FORMER)),
        without("itemId", () -> new RecentlyAddedMediaChangedEvent(ID, null, FORMER)),
        without("formerCertifications", () -> new RecentlyAddedMediaChangedEvent(ID, ID, null)));
  }

  private static Arguments without(String part, ThrowingCallable create) {
    return Arguments.of(part, create);
  }
}
