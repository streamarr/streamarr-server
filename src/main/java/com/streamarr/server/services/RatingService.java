package com.streamarr.server.services;

import com.streamarr.server.domain.metadata.Rating;
import com.streamarr.server.repositories.RatingRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class RatingService {

  private final RatingRepository ratingRepository;
  private final TitleVisibilityService titleVisibility;

  public Rating addRating(String source, String value) {
    return ratingRepository.save(Rating.builder().source(source).value(value).build());
  }

  /** Empty for an id without a rating, and for a rating of a movie hidden from the Profile. */
  public Optional<Rating> findById(AuthenticatedIdentity identity, UUID ratingId) {
    var rating = ratingRepository.findById(ratingId);
    if (rating.isPresent() && rating.get().getMovie() == null) {
      return rating;
    }

    // An unknown id runs the same check, so the time of an answer does not tell of a hidden movie.
    var movieId = rating.map(found -> found.getMovie().getId()).orElse(ratingId);
    if (!titleVisibility.mayLookUp(identity, movieId)) {
      return Optional.empty();
    }

    return rating;
  }
}
