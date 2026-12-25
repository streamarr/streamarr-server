package com.streamarr.server.graphql.resolvers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.AuditFieldSetter;
import com.streamarr.server.domain.metadata.Rating;
import com.streamarr.server.fakes.FakeAuthorizationDecider;
import com.streamarr.server.repositories.auth.ContentVisibilityFactsRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.RatingService;
import com.streamarr.server.services.authorization.SecurityContextAuthorizationService;
import com.streamarr.server.support.security.WithProfileContext;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@Tag("UnitTest")
@EnableDgsTest
@WithProfileContext
@SpringBootTest(
    classes = {
      RatingResolvers.class,
      SecurityContextAuthorizationService.class,
      FakeAuthorizationDecider.class
    })
@DisplayName("Rating Resolver Tests")
class RatingResolversTest {

  @Autowired private DgsQueryExecutor dgsQueryExecutor;

  @MockitoBean private UserAccountRepository userAccountRepository;
  @MockitoBean private ContentVisibilityFactsRepository contentVisibilityFactsRepository;
  @MockitoBean private RatingService ratingService;

  @Test
  @DisplayName("Should return rating when valid ID provided")
  void shouldReturnRatingWhenValidIdProvided() {
    var ratingId = UUID.randomUUID();
    var rating = Rating.builder().source("IMDb").value("8.5").build();
    rating.setId(ratingId);
    AuditFieldSetter.setCreatedBy(rating, UUID.randomUUID());

    when(ratingService.findById(any(), eq(ratingId))).thenReturn(Optional.of(rating));

    String source =
        dgsQueryExecutor.executeAndExtractJsonPath(
            String.format("{ rating(id: \"%s\") { source value } }", ratingId),
            "data.rating.source");

    assertThat(source).isEqualTo("IMDb");
  }

  @Test
  @DisplayName("Should return background-created rating when creator absent")
  @SuppressWarnings("unchecked")
  void shouldReturnBackgroundCreatedRatingWhenCreatorAbsent() {
    var ratingId = UUID.randomUUID();
    var rating = Rating.builder().source("TMDB").value("7.5").build();
    rating.setId(ratingId);

    when(ratingService.findById(any(), eq(ratingId))).thenReturn(Optional.of(rating));

    var result =
        dgsQueryExecutor.execute(
            String.format("{ rating(id: \"%s\") { source createdBy } }", ratingId));

    assertThat(result.getErrors()).isEmpty();
    var data = result.<Map<String, Object>>getData();
    var ratingData = (Map<String, Object>) data.get("rating");
    assertThat(ratingData).containsEntry("source", "TMDB").containsEntry("createdBy", null);
  }

  @Test
  @DisplayName("Should create rating when valid input provided")
  void shouldCreateRatingWhenValidInputProvided() {
    var savedRating = Rating.builder().source("IMDb").value("8.5").build();
    savedRating.setId(UUID.randomUUID());

    when(ratingService.addRating("IMDb", "8.5")).thenReturn(savedRating);

    String source =
        dgsQueryExecutor.executeAndExtractJsonPath(
            """
            mutation {
              addRating(input: { source: "IMDb", value: "8.5" }) {
                source
                value
              }
            }
            """,
            "data.addRating.source");

    assertThat(source).isEqualTo("IMDb");
  }

  @Test
  @DisplayName("Should reject a rating author when the client supplies one")
  void shouldRejectARatingAuthorWhenTheClientSuppliesOne() {
    var savedRating = Rating.builder().source("IMDb").value("8.5").build();
    savedRating.setId(UUID.randomUUID());
    when(ratingService.addRating("IMDb", "8.5")).thenReturn(savedRating);

    var result =
        dgsQueryExecutor.execute(
            String.format(
                """
                mutation {
                  addRating(input: { source: "IMDb", value: "8.5", userId: "%s" }) { source }
                }
                """,
                UUID.randomUUID()));

    assertThat(result.getErrors())
        .singleElement()
        .satisfies(error -> assertThat(error.getMessage()).contains("userId"));
  }

  @Test
  @DisplayName("Should return error when invalid ID provided")
  void shouldReturnErrorWhenInvalidIdProvided() {
    var result = dgsQueryExecutor.execute("{ rating(id: \"not-a-uuid\") { source } }");

    assertThat(result.getErrors()).isNotEmpty();
    assertThat(result.getErrors().get(0).getMessage()).contains("Invalid ID format");
  }
}
