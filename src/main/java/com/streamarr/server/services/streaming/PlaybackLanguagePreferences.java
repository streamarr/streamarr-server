package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.media.MediaFile;
import java.util.UUID;

/**
 * The language preference that applies to one media file for a Profile: the overrides of its movie
 * or episode, its season and its series, then the Profile's own preferences (ADR 0096). A file of
 * no title gets the Profile's own preferences.
 */
@FunctionalInterface
public interface PlaybackLanguagePreferences {

  LanguagePreference languagePreferenceFor(UUID profileId, MediaFile file);
}
