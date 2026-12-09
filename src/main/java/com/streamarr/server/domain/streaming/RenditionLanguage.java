package com.streamarr.server.domain.streaming;

import com.streamarr.server.domain.language.Language;
import java.util.Locale;
import java.util.Optional;
import lombok.NonNull;

/**
 * The language of a rendition's track, read from its stream's tag: the BCP 47 tag that the
 * rendition's {@code LANGUAGE} carries, and the English word that starts a {@code NAME} built for
 * it.
 */
public record RenditionLanguage(@NonNull String tag, @NonNull String word) {

  /** Empty when the stream names no language, or one that neither the table nor Java knows. */
  public static Optional<RenditionLanguage> of(StreamInfo stream) {
    var streamTag = stream.language().map(String::strip).orElse("");
    if (streamTag.isEmpty()) {
      return Optional.empty();
    }

    var known = Language.ofFileCode(streamTag).map(Language::tag);
    if (known.isPresent()) {
      return Optional.of(new RenditionLanguage(known.get(), wordOf(known.get())));
    }

    return ofUnlisted(Locale.forLanguageTag(streamTag.replace('_', '-')));
  }

  // A region or a script names no language, and Java names a language it does not know by its code.
  private static Optional<RenditionLanguage> ofUnlisted(Locale locale) {
    var language = locale.getLanguage();
    if (language.isEmpty()
        || locale.getDisplayLanguage(Locale.ENGLISH).equalsIgnoreCase(language)) {
      return Optional.empty();
    }

    var tag = locale.toLanguageTag();
    return Optional.of(new RenditionLanguage(tag, wordOf(tag)));
  }

  private static String wordOf(String tag) {
    return Locale.forLanguageTag(tag).getDisplayName(Locale.ENGLISH);
  }
}
