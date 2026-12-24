# Client conformance

## Live-list conformance

`live-lists.json` contains shared examples for web and Apple clients, pinned and vendored with the server schema. Client tests apply these inputs through their real list/cache adapters and compare against the literal expected IDs. Neither client decodes or derives the supplied order keys.

Continue Watching starts from the first 12 or 20 entries for the client's shelf cap. Each step follows the preceding step. Every event fixture has positive progress, including nonmembers: membership comes exclusively from `placement`. `RemovedFromList` names an item that is not in the list by its `nodeId`; a `ContinueWatchingEdge` carries its opaque order key and node identity. Removals do not backfill; an eligible existing item can move to the tail, and a new item can occupy a free slot.

Library scenarios load `initialLoaded` entries from `initial`, in `pageSize` pages, apply `change`, recover against `recovered`, then apply `followUp`. The ordered arrays represent the server's results; cursors in the test adapters identify these fixture entries. `startLetter` is an initial seek anchor, and recovery must preserve the coverage already established by the window. The scenarios cover a move between pages and an insertion before an alphabet anchor when the window has already reached the true start.

`LiveListContractIT` saves each Library scenario's titles and requires the server's TITLE order to match the listed order, so these orderings stay the server's real results.

Update these fixtures deliberately when an accepted contract changes, then update both client pins and run both consumers. A fixture change does not itself authorize changing the contract.

`edgeCases` are independent subscription scenarios, each starting with movies `a` and `b` in that order, with their IDs as order keys. `placements` is the delivered `continueWatching` list. Adapters add the cursor and the missing card data to each edge. They preserve null placements, null nodes and null card fields, and add nothing to a `RemovedFromList`. `errorPaths` are GraphQL response paths, including list indices. Each path leads to a null, because GraphQL never delivers a value at the path of an error. A client applies an edge as a whole, so an edge that lost a field to an error keeps its item where it is. Send a usable `movie-1` watch-state update alongside each scenario and, when its error path names `items[1]`, a second entity whose named field is null. Assert both that independent update and the literal expected shelf IDs before recovery completes. Both clients execute these cases through their public subscription path and real normalized cache.

`edgeCases` cover only the Continue Watching placements. Library and Recently added changes follow the same rule (ADR 0136), and each client's own tests cover it: only `RemovedFromList` removes membership, while a null placement or an edge with a null node preserves it.

## Home failure and recovery

Run the 16 scenarios in [home-failures.json](home-failures.json) independently in Swift Testing and Vitest. Start each with a fresh normalized cache for Profile `p1` in Household `h1` and open Home. Drive the client's real loading, retry and shared recovery paths through a stub transport. Apply `steps` in order. Hold each operation until its response step, including cancelled work.

### Responses

Deliver the entire `data` and `errors` of a step together. A missing `errors` array means success. For `networkError: "transient"`, fail the operation at the transport without delivering GraphQL data. The `response` value identifies the scope to complete.

| `response` | Fields supplied |
| --- | --- |
| `home` | Both `continueWatching` and `libraries`, including each library's `items`, in a single Home result |
| `continueWatching` | Only `continueWatching` |
| `libraries` | The library list and its `items` in server order |
| `library` | One `library(id: …)` with its `id` and `items` |

Expand each array of movie IDs (`continueWatching` or `items`) to a connection with those edges. Supply the remaining selection fields, including stable library names and valid movie data. Preserve IDs across steps. An empty array is a success that replaces previous data. Keep an explicit null as null. In a targeted response, omit unselected fields entirely. In Swift, use `response` to distinguish unselected fields from selected fields decoded as `nil`.

Pass through each error's `message`, `extensions.code` and `path`. Preserve numeric indices. For example, `["libraries", 1, "items"]` refers to the second library in **this response**, even if the cache had a different order. A targeted retry can return `["library", "items"]`. Let the client associate paths with sections. Never supply the expected failure list as input.

### Actions

- `retry` activates the `target` row or the panel (`page`). Retry only the failed sections in that scope and their missing dependencies. A row can use a targeted query. The assertions concern visible and cached results, independent of request count. Keep working content and the Retry control in place, show progress and ignore repeated presses while pending.
- `refresh` triggers shared revalidation on return or reconnect. If a retry is pending, leave Home and cancel it before returning. A transient network or `INTERNAL` error silently retains the last success for this identity, including an empty result.
- `switchIdentity` replaces the store and socket and opens Home for the supplied `profile` and `household`. Clear private state immediately.
- A response marked `from` completes the cancelled `retry` or the previous identity's `refresh`. Release it even if cancelled. Neither its data nor its errors may affect the current Home or cache.

A `FORBIDDEN` error immediately hides the refused content, including any derived billboard, until an authorized result arrives. Keep credentials. Refusing the list hides its dependent shelves. Refusing one shelf leaves the others available. Use the server's sanitized explanation.

### Checkpoints

After each response and identity switch, let the client process it, then compare with the literal `expected` before releasing more work. Assert the page, displayed shelves and failures, and check the corresponding membership through the real cache. Compare arrays in order. `visible` names nonempty shelves, each with one movie at the same position in `itemIds`. Omit empty headings. `failed` names the sections represented by rows or the panel. Read Continue Watching first, then the list failure or Recently added in server library order, regardless of error order.

| `page` | Expected presentation |
| --- | --- |
| `loading` | No usable titles yet and work pending. Defer empty guidance and the failure panel. |
| `content` | Keep populated shelves available. Show a FailureRow with the cause and Retry for each failed section without a valid result. |
| `empty` | All sections succeeded and there are no titles. Show empty guidance once. |
| `failure` | Work settled without usable titles and at least one section failed. Show one FailurePanel with the cause, Retry and a way out. Keep navigation available. |

If results arrive progressively, show titles as soon as available. During a panel retry, keep a pending list retry busy until one dependent shelf has titles or all settle. A failed shelf can offer Retry as soon as other content is visible. The fixture requires no intermediate sibling completions.

Check focus, scroll position and billboard eligibility in platform tests. Late content leaves the viewer in place. Move focus to recovered content only if it stayed on Retry. ADRs 0042, 0046 and 0048 govern subscription recovery, shelf caps and normalized list membership.

Validate a fixture update with `jq -e '.scenarios | length == 16' contracts/home-failures.json` from the server root, update both client pins and run all scenarios through both adapters. Reject missing checkpoints, mismatched error paths and unconsumed responses in the adapters.
