package com.streamarr.server.domain.streaming;

import static com.streamarr.server.domain.streaming.RenditionCharacteristic.DESCRIBES_MUSIC_AND_SOUND;
import static com.streamarr.server.domain.streaming.RenditionCharacteristic.DESCRIBES_VIDEO;
import static com.streamarr.server.domain.streaming.RenditionCharacteristic.TRANSCRIBES_SPOKEN_DIALOG;

import com.streamarr.server.domain.language.Language;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;

/**
 * The {@code NAME} and characteristics of each rendition in one audio or subtitle group (ADR 0043).
 * Each method takes the group's tracks in file order and returns one {@link RenditionName} per
 * track, in the same order. Every name is unique within the group and safe to write into a quoted
 * string.
 */
public final class RenditionNames {

  private static final int WHOLE_WORD_FLAGS =
      Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;

  private static final Pattern BRACKETED_SDH_TOKEN =
      Pattern.compile("\\(\\s*SDH\\s*\\)|\\[\\s*SDH\\s*\\]", WHOLE_WORD_FLAGS);

  private static final Pattern SDH_TOKEN = Pattern.compile("\\bSDH\\b", WHOLE_WORD_FLAGS);

  private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+");

  // The characters that can separate an SDH token from the rest of a name, as in "English - SDH".
  private static final String SEPARATORS = "-–—·,:|";

  private static final String UNKNOWN_LANGUAGE = "Unknown";

  private RenditionNames() {}

  /** The names of a subtitle group's renditions, one per track, in the order given. */
  public static List<RenditionName> forSubtitleTracks(@NonNull List<StreamInfo> tracks) {
    var group = tracks.stream().map(RenditionNames::subtitleTrack).toList();
    var names = withoutSdhTokens(baseNames(group));
    return renditionNames(group, numbered(names));
  }

  /** The names of an audio group's renditions, one per track, in the order given. */
  public static List<RenditionName> forAudioTracks(@NonNull List<AudioRenditionTrack> tracks) {
    var group = tracks.stream().map(RenditionNames::audioTrack).toList();
    var names = withFormatOnCollisions(baseNames(group));
    return renditionNames(group, numbered(names));
  }

  private static Track subtitleTrack(StreamInfo stream) {
    var written = WrittenNames.writtenName(stream);
    var sdh = stream.hearingImpaired().orElse(false) || WrittenNames.hasSdhWord(stream);
    var commentary =
        stream.comment().orElse(false) || written.filter(WrittenNames::isCommentary).isPresent();

    var flags = new ArrayList<String>();
    if (commentary) {
      flags.add("Commentary");
    }

    if (stream.isForced()) {
      flags.add("Forced");
    }

    if (sdh) {
      flags.add("SDH");
    }

    var characteristics = Set.<RenditionCharacteristic>of();
    if (sdh) {
      characteristics = Set.of(TRANSCRIBES_SPOKEN_DIALOG, DESCRIBES_MUSIC_AND_SOUND);
    }

    // A written name that holds only the SDH token names nothing beyond the flag.
    var candidate =
        written.map(RenditionNames::sanitized).filter(name -> !withoutSdhToken(name).isEmpty());
    return Track.builder()
        .candidate(candidate)
        .builtName(builtName(stream, flags))
        .characteristics(characteristics)
        .sdh(sdh)
        .formatAndLayout(Optional.empty())
        .build();
  }

  private static Track audioTrack(AudioRenditionTrack rendition) {
    var stream = rendition.stream();
    var written = WrittenNames.writtenName(stream);
    // Any disposition outranks the words of the written name.
    var markingName = written.filter(_ -> !hasAnyDisposition(stream));
    var commentary =
        stream.comment().orElse(false)
            || markingName.filter(WrittenNames::isCommentary).isPresent();
    var audioDescription =
        hasAudioDescriptionDisposition(stream)
            || markingName.filter(WrittenNames::isAudioDescription).isPresent();

    var flags = new ArrayList<String>();
    if (commentary) {
      flags.add("Commentary");
    }

    if (audioDescription) {
      flags.add("Audio description");
    }

    if (hasDisposition(stream, AudioStreamProperties::cleanEffects)) {
      flags.add("Music and effects");
    }

    var characteristics = Set.<RenditionCharacteristic>of();
    if (audioDescription) {
      characteristics = Set.of(DESCRIBES_VIDEO);
    }

    return Track.builder()
        .candidate(written.map(RenditionNames::sanitized))
        .builtName(builtName(stream, flags))
        .characteristics(characteristics)
        .formatAndLayout(AudioFormatAndLayout.of(rendition))
        .build();
  }

  private static boolean hasAnyDisposition(StreamInfo stream) {
    return stream.comment().orElse(false)
        || hasAudioDescriptionDisposition(stream)
        || hasDisposition(stream, AudioStreamProperties::cleanEffects);
  }

  private static boolean hasAudioDescriptionDisposition(StreamInfo stream) {
    return hasDisposition(stream, AudioStreamProperties::visualImpaired)
        || hasDisposition(stream, AudioStreamProperties::descriptions);
  }

  private static boolean hasDisposition(
      StreamInfo stream, Predicate<AudioStreamProperties> disposition) {
    return stream.audioProperties().filter(disposition).isPresent();
  }

  // A quoted string cannot hold a carriage return, a line feed or a double quote (RFC 8216 section
  // 4.2), and VLC's and FFmpeg's HLS readers drop a backslash.
  private static String sanitized(String name) {
    return name.replace('\r', ' ').replace('\n', ' ').replace('"', '\'').replace('\\', '/');
  }

  private static String builtName(StreamInfo stream, List<String> flags) {
    return Stream.concat(Stream.of(languageWord(stream)), flags.stream())
        .collect(Collectors.joining(" "));
  }

  private static String languageWord(StreamInfo stream) {
    var tag = stream.language().map(String::strip).orElse("");
    if (tag.isEmpty()) {
      return UNKNOWN_LANGUAGE;
    }

    var known = Language.ofFileCode(tag);
    if (known.isPresent()) {
      return Locale.forLanguageTag(known.get().tag()).getDisplayName(Locale.ENGLISH);
    }

    return localeLanguageWord(tag);
  }

  // Unknown unless the language itself has a display name: a region or a script names no language.
  private static String localeLanguageWord(String tag) {
    var locale = Locale.forLanguageTag(tag);
    var language = locale.getLanguage();
    var displayLanguage = locale.getDisplayLanguage(Locale.ENGLISH);
    if (language.isEmpty()
        || displayLanguage.isBlank()
        || displayLanguage.equalsIgnoreCase(language)) {
      return UNKNOWN_LANGUAGE;
    }

    return locale.getDisplayName(Locale.ENGLISH);
  }

  private static List<BaseName> baseNames(List<Track> group) {
    var candidates = group.stream().flatMap(track -> track.candidate().stream()).toList();
    return group.stream().map(track -> baseName(track, candidates)).toList();
  }

  private static BaseName baseName(Track track, List<String> candidates) {
    return track
        .candidate()
        .filter(candidate -> Collections.frequency(candidates, candidate) == 1)
        .map(candidate -> new BaseName(track, candidate, false))
        .orElseGet(() -> new BaseName(track, track.builtName(), true));
  }

  // AVPlayer appends " SDH" to the name of an SDH rendition itself. The name keeps the token only
  // when the token alone tells the track apart from a track that is not SDH.
  private static List<String> withoutSdhTokens(List<BaseName> baseNames) {
    var plainNames =
        baseNames.stream()
            .filter(base -> !base.track().sdh())
            .map(BaseName::name)
            .collect(Collectors.toSet());
    return baseNames.stream().map(base -> nameWithoutSdhToken(base, plainNames)).toList();
  }

  private static String nameWithoutSdhToken(BaseName base, Set<String> plainNames) {
    if (!base.track().sdh()) {
      return base.name();
    }

    var withoutToken = withoutSdhToken(base.name());
    if (plainNames.contains(withoutToken)) {
      return base.name();
    }

    return withoutToken;
  }

  // A bracketed token holds the bare token too, so a name without the bare token stays as written.
  private static String withoutSdhToken(String name) {
    if (!SDH_TOKEN.matcher(name).find()) {
      return name;
    }

    var withoutBracketedTokens = BRACKETED_SDH_TOKEN.matcher(name).replaceAll(" ");
    var withoutTokens = SDH_TOKEN.matcher(withoutBracketedTokens).replaceAll(" ");
    return stripSeparators(WHITESPACE_RUN.matcher(withoutTokens).replaceAll(" "));
  }

  private static String stripSeparators(String text) {
    var start = 0;
    var end = text.length();
    while (start < end && isSeparator(text.charAt(start))) {
      start++;
    }

    while (end > start && isSeparator(text.charAt(end - 1))) {
      end--;
    }

    return text.substring(start, end);
  }

  private static boolean isSeparator(char character) {
    return Character.isWhitespace(character) || SEPARATORS.indexOf(character) >= 0;
  }

  // The source's format and layout tell apart untitled tracks that share a language and flags. A
  // written name never takes them.
  private static List<String> withFormatOnCollisions(List<BaseName> baseNames) {
    var names = baseNames.stream().map(BaseName::name).toList();
    return baseNames.stream().map(base -> nameWithFormat(base, names)).toList();
  }

  private static String nameWithFormat(BaseName base, List<String> names) {
    if (!isCollidingBuiltName(base, names)) {
      return base.name();
    }

    return base.track()
        .formatAndLayout()
        .map(formatAndLayout -> base.name() + " · " + formatAndLayout)
        .orElse(base.name());
  }

  private static boolean isCollidingBuiltName(BaseName base, List<String> names) {
    return base.built() && Collections.frequency(names, base.name()) > 1;
  }

  // The first track with a name keeps it. Each later one takes the smallest trailing number that
  // gives a name no track has.
  private static List<String> numbered(List<String> names) {
    var taken = new HashSet<>(names);
    var seen = new HashSet<String>();
    var numbered = new ArrayList<String>(names.size());
    for (var name : names) {
      if (seen.add(name)) {
        numbered.add(name);
        continue;
      }

      var free = freeNumberedName(name, taken);
      taken.add(free);
      numbered.add(free);
    }

    return List.copyOf(numbered);
  }

  private static String freeNumberedName(String name, Set<String> taken) {
    return IntStream.iterate(2, number -> number + 1)
        .mapToObj(number -> name + " " + number)
        .filter(numbered -> !taken.contains(numbered))
        .findFirst()
        .orElseThrow();
  }

  private static List<RenditionName> renditionNames(List<Track> group, List<String> names) {
    return IntStream.range(0, group.size())
        .mapToObj(index -> new RenditionName(names.get(index), group.get(index).characteristics()))
        .toList();
  }

  @Builder
  private record Track(
      @NonNull Optional<String> candidate,
      @NonNull String builtName,
      @NonNull Set<RenditionCharacteristic> characteristics,
      boolean sdh,
      @NonNull Optional<String> formatAndLayout) {}

  // A track's name before the SDH token, format and number rules. It is built from the language
  // and the flags when no unique written name names the track.
  private record BaseName(Track track, String name, boolean built) {}
}
