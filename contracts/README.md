# Client conformance

## Live-list conformance

`live-lists.json` contains shared examples for web and Apple clients, pinned and vendored with the server schema. Client tests apply these inputs through their real list/cache adapters and compare against the literal expected IDs. Neither client decodes or derives the supplied order keys.

Continue Watching starts from the first 12 or 20 entries for the client's shelf cap. Each step follows the preceding step. Every event fixture has positive progress, including nonmembers: membership comes exclusively from `change.edge`. A null edge is an explicit departure; a non-null edge carries its opaque order key and node identity. Removals do not backfill; an eligible existing item can move to the tail, and a new item can occupy a free slot.

Library scenarios load `initialLoaded` entries from `initial`, in `pageSize` pages, apply `change`, recover against `recovered`, then apply `followUp`. The ordered arrays represent the server's results; cursors in the test adapters identify these fixture entries. `startLetter` is an initial seek anchor, and recovery must preserve the coverage already established by the window. The scenarios cover a move between pages and an insertion before an alphabet anchor when the window has already reached the true start.

`LiveListContractIT` saves each Library scenario's titles and requires the server's TITLE order to match the listed order, so these orderings stay the server's real results.

Update these fixtures deliberately when an accepted contract changes, then update both client pins and run both consumers. A fixture change does not itself authorize changing the contract.

`edgeCases` are independent subscription scenarios, each starting with movies `a` and `b` in that order. `changes` is the delivered Continue Watching list; adapters add only selection fields (typename, cursor, card data), preserving null edges and null nodes. `errorPaths` are GraphQL response paths, including list indices and ancestor paths. Send a usable `movie-1` watch-state update alongside each scenario and a failed second entity when its error path names `items[1]`. Assert both that independent update and the literal expected shelf IDs before recovery completes. Both clients execute these cases through their public subscription path and real normalized cache.

`edgeCases` cover only the Continue Watching change list. Library changes follow the same null and error rule, stated in the Library SDL, and each client's own Library tests cover it: an explicit null edge removes membership, while a failed edge or a non-null edge with a null node preserves it.

## Home failure and recovery

Run each named scenario in [home-failures.json](home-failures.json) independently in Swift Testing and Vitest. Open Home with a fresh store for Profile `p1` in Household `h1`. Drive the real Home loading and recovery paths with stubbed reads. Apply `steps` in order, letting the client process each step before continuing. At each `expected`, compare the displayed state with the literal arrays before releasing any other results. Leave outstanding reads pending without sleeps or assumptions about transport calls.

### Inputs

- A `read` step completes one logical read. `continueWatching` and `libraries` can finish independently. For `libraries`, `ids` lists library IDs in server order. Each ID (such as `b`) also names that library's Recently added read and shelf. For either kind of shelf, `ids` holds item IDs. An empty array is a successful result. Adapters supply valid selection fields and preserve fixture identities across steps.
- `error` replaces `ids`. Use a temporary network failure for `transient`, a fixture label. For `FORBIDDEN`, use the server's GraphQL code and the supplied `message` on the named read. Keep credentials. Hide the refused data immediately, including any derived billboard, until an authorized result arrives. A list refusal covers its dependent shelves. A single shelf refusal affects only that shelf.
- `action: retry` activates Retry on the `target` row or on the panel (`page`). Retry only failed reads in that scope and their dependencies. Keep the control in place with progress. A repeated activation while pending shares the same work.
- `action: refresh` triggers shared revalidation on return or reconnect. A transient failure silently retains the last success for this identity, including emptiness. When a retry is still pending, simulate leaving Home and cancelling that retry before returning for the refresh.
- `action: switchIdentity` replaces the store and socket and opens Home for the supplied `profile` and `household`. Release a step marked `from` against the held read from the previous identity (`initial`) or cancelled retry (`retry`). Deliver it even if cancelled to exercise isolation. All other completions belong to the current work.

### Checkpoints

`visible` lists nonempty shelf IDs in display order. Each has one movie in these examples, with its ID at the same position in `itemIds`. Omit empty headings. `failed` lists the sections represented by rows or the panel in Home order, including any being retried. Continue Watching comes first, then the `libraries` row when present, then Recently added in library order.

If Continue Watching recovers first on a panel retry, show it immediately. Keep the `libraries` Retry busy until a Recently added shelf has titles or all shelf reads started by that retry settle, whichever happens first. If `a` fails while `b` is pending, `failed` is temporarily `["libraries", "a"]`. The Retry for `a` is already available. When `b` succeeds, remove the list row and keep the failure for `a`.

| `page` | Expected presentation |
| --- | --- |
| `loading` | No usable shelf yet and reads pending. Defer empty guidance and the failure panel. |
| `content` | Show available shelves immediately and a FailureRow with cause and Retry in each failed section's place. |
| `empty` | All reads have successful results and every shelf is empty. Show the platform's existing guidance. |
| `failure` | No usable shelf and at least one failure after settlement. Show one FailurePanel with cause, Retry and a way out. Retain navigation and keep the panel during retry. |

Check focus and scroll position in platform tests. Late content must leave the reader in place. Move focus to recovered content only if it stayed on Retry. The optional billboard may use only authorized content. These read scenarios leave subscription ordering, shared recovery, shelf caps and normalized list membership under ADRs 0042, 0046 and 0048.
