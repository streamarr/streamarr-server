package com.streamarr.server.repositories;

import static com.streamarr.server.jooq.generated.tables.Episode.EPISODE;
import static com.streamarr.server.jooq.generated.tables.Movie.MOVIE;
import static com.streamarr.server.jooq.generated.tables.Season.SEASON;
import static com.streamarr.server.jooq.generated.tables.Series.SERIES;
import static org.jooq.impl.DSL.exists;
import static org.jooq.impl.DSL.falseCondition;
import static org.jooq.impl.DSL.noCondition;
import static org.jooq.impl.DSL.or;
import static org.jooq.impl.DSL.selectOne;

import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.HideEverything;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.RatingCeiling;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.Unrestricted;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.experimental.UtilityClass;
import org.jooq.Condition;
import org.jooq.Field;

/**
 * Leaves the titles that a Profile's policy hides out of a query (ADR 0015). The policy itself
 * lists the certifications it shows, so the rule stays in one place.
 */
@UtilityClass
public class ContentVisibilityConditions {

  public Condition showsMovie(ContentVisibilityPolicy policy) {
    return whenRestricted(
        policy,
        ceiling -> shows(ceiling, MOVIE.CONTENT_RATING_COUNTRY, MOVIE.CONTENT_RATING_VALUE));
  }

  public Condition showsSeries(ContentVisibilityPolicy policy) {
    return whenRestricted(
        policy,
        ceiling -> shows(ceiling, SERIES.CONTENT_RATING_COUNTRY, SERIES.CONTENT_RATING_VALUE));
  }

  /** For the id of a movie or an episode. A null id names no title and stays hidden. */
  public Condition showsMovieOrEpisode(ContentVisibilityPolicy policy, Field<UUID> itemId) {
    return whenRestricted(
        policy,
        ceiling ->
            exists(selectOne().from(MOVIE).where(MOVIE.ID.eq(itemId)).and(showsMovie(ceiling)))
                .or(
                    exists(
                        selectOne()
                            .from(EPISODE)
                            .join(SEASON)
                            .on(SEASON.ID.eq(EPISODE.SEASON_ID))
                            .join(SERIES)
                            .on(SERIES.ID.eq(SEASON.SERIES_ID))
                            .where(EPISODE.ID.eq(itemId))
                            .and(showsSeries(ceiling)))));
  }

  private static Condition whenRestricted(
      ContentVisibilityPolicy policy, Function<RatingCeiling, Condition> condition) {
    return switch (policy) {
      case Unrestricted _ -> noCondition();
      case RatingCeiling ceiling -> condition.apply(ceiling);
      case HideEverything _ -> falseCondition();
    };
  }

  private static Condition shows(
      RatingCeiling ceiling, Field<String> country, Field<String> value) {
    var valuesByCountry =
        ceiling.shownCertifications().stream()
            .collect(
                Collectors.groupingBy(
                    ContentRating::country,
                    Collectors.mapping(ContentRating::value, Collectors.toList())));
    return or(
        valuesByCountry.entrySet().stream()
            .map(shown -> country.eq(shown.getKey()).and(value.in(shown.getValue())))
            .toList());
  }
}
