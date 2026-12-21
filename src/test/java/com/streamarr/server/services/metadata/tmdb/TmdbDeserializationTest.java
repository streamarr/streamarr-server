package com.streamarr.server.services.metadata.tmdb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.exc.InvalidNullException;

@Tag("UnitTest")
@DisplayName("TMDB Deserialization Tests")
class TmdbDeserializationTest {

  private final ObjectMapper objectMapper = new ObjectMapper();

  @Test
  @DisplayName("Should deserialize movie when credits id is null")
  void shouldDeserializeMovieWhenCreditsIdIsNull() {
    var json =
        """
        {
          "id": 27205,
          "title": "Inception",
          "adult": false,
          "video": false,
          "credits": {
            "id": null,
            "cast": [],
            "crew": []
          }
        }
        """;

    var movie = objectMapper.readValue(json, TmdbMovie.class);

    assertThat(movie.getCredits().getId()).isNull();
  }

  @Test
  @DisplayName("Should reject movie alternative titles when TMDB lists a null title")
  void shouldRejectMovieAlternativeTitlesWhenTmdbListsANullTitle() {
    var json =
        """
        { "id": 501, "titles": [null] }
        """;

    assertThatThrownBy(() -> objectMapper.readValue(json, TmdbAlternativeTitles.class))
        .isInstanceOf(InvalidNullException.class);
  }

  @Test
  @DisplayName("Should reject series alternative titles when TMDB lists a null title")
  void shouldRejectSeriesAlternativeTitlesWhenTmdbListsANullTitle() {
    var json =
        """
        { "id": 601, "results": [null] }
        """;

    assertThatThrownBy(() -> objectMapper.readValue(json, TmdbTvAlternativeTitles.class))
        .isInstanceOf(InvalidNullException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"{\"id\": 501}", "{\"id\": 501, \"titles\": null}"})
  @DisplayName("Should decode movie alternative titles without titles when TMDB sends no list")
  void shouldDecodeMovieAlternativeTitlesWithoutTitlesWhenTmdbSendsNoList(String json) {
    var alternativeTitles = objectMapper.readValue(json, TmdbAlternativeTitles.class);

    assertThat(alternativeTitles.getTitles()).isNullOrEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"{\"id\": 601}", "{\"id\": 601, \"results\": null}"})
  @DisplayName("Should decode series alternative titles without titles when TMDB sends no list")
  void shouldDecodeSeriesAlternativeTitlesWithoutTitlesWhenTmdbSendsNoList(String json) {
    var alternativeTitles = objectMapper.readValue(json, TmdbTvAlternativeTitles.class);

    assertThat(alternativeTitles.getResults()).isNullOrEmpty();
  }
}
