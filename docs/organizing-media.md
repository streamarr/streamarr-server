# Organize your movies and TV series

Add `Movies/` as a movie library and `TV Shows/` as a series library. Leave
their shared parent `Media/` out of both libraries. You can choose your own
names for these folders.

## Recommended layout

```text
Media/
├── Movies/
│   └── Glass Orchard (2022)/
│       ├── Glass Orchard (2022).mkv
│       └── Glass Orchard (2022).en.srt
└── TV Shows/
    └── Copper Coast (2019)/
        ├── Season 00/
        │   └── Copper Coast - S00E01.mkv
        └── Season 01/
            ├── Copper Coast - S01E01 - The Beacon.mkv
            └── Copper Coast - S01E02.mkv
```

- **Movies** — Use `Title (Year)/Title (Year).mkv`. The release year helps
  distinguish movies with the same name. Put quality labels after the year.
- **TV series** — Use `Title (Year)/Season 01/Title - S01E02.mkv`. The year is
  when the **series** first aired. Keep it the same for every season.
- **Episodes** — Use the season and episode numbers on [TMDB](https://www.themoviedb.org/).
  `S01E02` means season 1, episode 2. The episode title is optional. Keep one
  episode per file so each episode can be matched separately.
- **Specials** — Use `Season 00` and the special's number on TMDB. Keep trailers,
  samples, and other clips outside the library unless they have an episode number.

## Other supported layouts and filenames

If your library already uses one of these layouts, you can keep it. The movie
examples start inside `Movies/` and the series examples start inside `TV Shows/`.

### Movies

| Example | Where Streamarr gets the title and year |
| --- | --- |
| `Glass Orchard (2022).mp4` | The filename, directly inside the movie library |
| `Glass Orchard 2022.mkv` | The filename, even without parentheses around the year |
| `Glass Orchard (2022)/movie.mkv` | The parent folder, because the filename has no year |
| `Glass Orchard (2022)/Glass Orchard (2022) - 1080p.mkv` | The filename up to the quality label |

If both the filename and folder contain a year, Streamarr uses the filename.

### TV series

Keep each series in its own folder. These paths all identify season 2, episode 3.

| Example | How it works |
| --- | --- |
| `Copper Coast (2019)/Copper.Coast.S02E03.mkv` | The filename includes the season, so the season folder is optional. |
| `Copper Coast (2019)/Season 2/S02E03.mkv` | The series folder supplies the title. |
| `Copper Coast (2019)/Season 02/03 - The Ferry.mkv` | The folder supplies the season and the filename starts with the episode number. |
| `Copper Coast (2019)/S02/S02E03.mkv` | The folder uses the short form of the season number. |
| `Copper Coast (2019)/02/03.mkv` | Both the season folder and the episode filename are numeric. |
| `Copper Coast (2019)/Copper Coast 02x03.mkv` | An `x` separates the season and episode numbers. |
| `Copper Coast (2019)/Copper Coast Season 2 Episode 3.mkv` | The filename spells out the season and episode. |

**The season folder takes precedence.** For example, `Season 02/S01E05.mkv`
is read as season 2, episode 5. If a numbered episode has no season in either
place, Streamarr assumes season 1.

If you use short folder names like `S02`, include `S02E03` in the filename.
For a filename like `03 - The Ferry.mkv`, spell out `Season 02` so older
builds read the episode number correctly.

Streamarr also recognizes season names such as `Saison 2`, `Staffel 2`,
`Temporada 2`, `Stagione 2`, `Sæson 2`, `Series 2`, and `Сезон 2`.
In a series folder, `Specials` and `Extras` both mean season 0.

For shows identified by air date, use a filename such as
`Harbor News (2020)/Harbor News - 2024-05-16.mkv`. The date must match
an episode's air date on TMDB.

## Help Streamarr distinguish similar titles

If a title is ambiguous, add one provider ID after the year.
Put a **movie ID in the video filename**
or a **series ID in the series folder name**. Use the ID for the whole series,
even when you only have one season.

```text
Movies/Glass Orchard (2022)/Glass Orchard (2022) [tmdb-123456].mkv
TV Shows/Copper Coast (2019) [tmdb-654321]/Season 01/Copper Coast - S01E01.mkv
```

The IDs here are examples. Replace them with the number from the movie's
`/movie/` page or the series' `/tv/` page on TMDB. Streamarr also recognizes
IMDb tags such as `[imdb-tt1234567]` and TVDB series tags such as
`[tvdb-123456]`. Keep the title and year so Streamarr can search by name if
the ID lookup finds nothing.

## Video and subtitle files

The scanner recognizes `.avi`, `.flv`, `.m2t`, `.m2ts`, `.m4v`, `.mkv`, `.mov`,
`.mp4`, `.mpeg`, `.mpg`, `.mts`, `.ts`, `.webm`, and `.wmv`. Whether a file plays
directly depends on the device and the codecs inside the file.

Put external subtitles beside the video and copy its entire name up to the
extension, including any provider ID or quality label. You can add a language
and flags such as `forced` or `sdh` before `.srt`, `.ass`, `.ssa`, or `.vtt`.

```text
Copper Coast - S01E01 - The Beacon.mkv
Copper Coast - S01E01 - The Beacon.en.srt
Copper Coast - S01E01 - The Beacon.fr.forced.srt
```

## Nested folders and named seasons

These examples require a server build that includes [nested folder support (#1300)](https://github.com/streamarr/streamarr-server/pull/1300).
If you're unsure which build you have, use the [recommended layout](#recommended-layout).

| Layout | Example |
| --- | --- |
| A release folder inside a movie folder | `Glass Orchard (2022)/Release/movie.mkv` |
| A named season | `Copper Coast (2019)/Season 02 - The Crossing/S02E03.mkv` |
| A release folder inside a season | `Copper Coast (2019)/Season 02/Copper.Coast.S02E03.1080p/Copper.Coast.S02E03.mkv` |
| A group of series under one folder | `Shelf/Copper Coast (2019)/Season 02/Copper Coast - S02E03.mkv` |
| A grouped series with an alternate title in the filename | `Shelf/Night Harbor (2018) [tmdb-12345]/Season 1/Harbor.After.Dark.S01E01.mkv` |

For grouped series, keep the group folder name free of years and provider IDs.
Repeat the series title in the filename or put a provider ID on the series
folder. In the last example, the ID identifies `Night Harbor` even though the
filename says `Harbor After Dark`. A conflicting year in parentheses, provider,
or ID in the filename leaves the episode unmatched.

If the series title looks like a season folder name, such as `Extras`, use
the recommended layout without a group folder. If a folder spans several
seasons, include the season in every filename.

## Troubleshooting a scan

| Symptom | What to check |
| --- | --- |
| A file is missing | Check the library folder, library type, video extension, and the server's read access. Use real files and folders. The scanner skips symbolic links. |
| A movie or series is unmatched | Check the title and year against TMDB. [Add the correct provider ID](#help-streamarr-distinguish-similar-titles), then scan again. |
| A series matches but an episode is missing | Check the season folder and episode number against TMDB. A DVD or streaming service may number episodes differently. |
| An episode appears in the wrong season | Check for a conflicting season folder. Keep the folder and filename in agreement. |

An ordinary scan can skip files that already have a match. Ask the ServerAdmin
to review an incorrect match if it persists.
