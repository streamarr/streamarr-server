package com.streamarr.server.domain.visibility;

import com.streamarr.server.domain.AlphabetLetter;
import com.streamarr.server.domain.media.ContentRating;
import java.util.List;
import lombok.NonNull;

/** How many items under one letter of a Library carry the same certifications, or none. */
public record CertifiedItemCount(
    @NonNull AlphabetLetter letter, @NonNull List<ContentRating> certifications, int itemCount) {

  public CertifiedItemCount {
    certifications = List.copyOf(certifications);
  }
}
