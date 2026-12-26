# Library counts

`Library.itemCount` is the number of committed top-level movies or series in the
library. It is independent of the selected filter, sort and page. Seasons,
episodes and extra file versions do not increase it. An empty library returns zero.
For a Profile with a Content Ceiling, the total and the letters count only the titles
that it may see, so two Profiles can read different numbers for one library.
The total equals the sum of `alphabetIndex.count`, including `HASH` for titles
whose sort title does not start with an ASCII letter. Sort titles fold Latin
diacritics, so `Élite` counts under `E`; titles in other scripts count under `HASH`.

The upgrade migrations rebuild existing alphabet buckets from top-level movies and series,
removing legacy season/episode counts and stale buckets. A later upgrade re-encodes stored
sort titles from their display titles before rebuilding the buckets again. V105 rebuilds the
buckets once more and installs the triggers that keep them current.

Database triggers change the letter index in the transaction that adds, removes or
renames a top-level item, whichever path writes it: a scan, a refresh, a file change that
the library watcher reports, a missing-file removal or a cascade. The counts therefore grow
while a scan runs, and a stopped or failed operation leaves them correct without a recount.
No library operation recalculates them. Counts are not scan progress. The trigger's letter
rule matches the start-letter seek in `JooqQueryHelper.alphabetLetterField`;
`LibraryAlphabetIT` holds both to the same titles.

Both `library(id: ...)` and `libraries` expose the total. Total reads for multiple
libraries are batched. Authorization is the same as the corresponding queries:
a selected Profile is required. The current library queries expose every library
to a selected Profile; this field does not introduce an administrative restriction
or bypass a narrower query policy.

`LibraryItemCountChangedEvent` identifies the library of an item count notice.
`LibraryItemCountChangedPublisher` publishes it after the movie or series events of a
committed transaction. After a change to a movie or series commits, subscribers can read
the library's current `itemCount` and `alphabetIndex` in the notice. These values can
stay the same. Each server instance that changes a library sends at most one
item count notice for it every two seconds: the first change after a quiet interval sends
one at once, and the changes within an interval send one when it ends. A subscriber
can receive notices from several instances, and notices can arrive close together.
A Profile with a Content Ceiling gets a notice only when the counts of its visible
titles changed. It can also get one right after it subscribes, for a change that came
just before.
A rolled-back write publishes nothing. Watch-state changes of one Profile publish
nothing, because they change no count. Consumers read current
authoritative values when the event reaches them, rather than deriving a
whole-library total from their loaded items.
