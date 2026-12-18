# Streamarr Bruno collection

Use the `local` environment, then set `AUTH_EMAIL`, `AUTH_PASSWORD`, and `TMDB_TOKEN`
as secrets in Bruno. `AUTH_NEW_PASSWORD` is only needed for the manual password-change
request; `NEW_PROFILE_PIN` is only needed for the manual `GraphQL/Set Profile PIN` request.
Configure both through Bruno's local secret store. Replace the non-secret resource IDs and local
library path as needed.

The `local` environment targets `http://localhost:8080` by default. To point Bruno at another
server, copy `.env.sample` to `.env` in this folder (git ignores it) and set `STREAMARR_BASE_URL`.
Both the desktop app and the CLI read that file, so the committed environment never carries a
machine-specific address. `--env-var BASE_URL=...` still overrides it for a single CLI run.

For a configured server, run `Auth/Public/Login` before protected requests. On a fresh
server, run `Auth/Public/Setup (one time)` instead. Both requests keep the returned access and refresh
tokens in Bruno runtime variables; issued tokens are never persisted in the collection.
Use Bruno CLI 4.0 or newer. If its cookie jar contains the script-readable
`__Host-XSRF-TOKEN` issued by the status request, every unsafe public auth request echoes it in
`X-XSRF-TOKEN` as the browser contract requires. The scripts also recognize the unprefixed cookie
reserved for the development profile in server PR #266; production never emits that fallback.
`Auth/Public/Refresh Tokens` replaces the access token and captures a rotated refresh token when
the response includes one.

Requests under `GraphQL` inherit `Bearer {{ACCESS_TOKEN}}`. The `TMDB` folder has its own
inherited bearer configuration backed by the separate `TMDB_TOKEN` secret.
The token in a stream session's `streamUrl` is a short-lived playback token, not the API
access token.

`GraphQL/Get Me` chains the selected or first unlocked Profile that has no PIN for
`Auth/Session/Select Profile`. If none qualifies, it clears `PROFILE_ID`; selecting a
PIN-protected Profile requires setting the ID and supplying its `pin` through a Bruno
local secret in that request body.

Requests under `Streaming` exercise the HLS delivery routes. Run `GraphQL/Create Stream
Session` first: it chooses a new `PLAYBACK_SESSION_ID`, sends it as `ps` on the request, and
captures `STREAM_URL`, `STREAM_SESSION_ID`, and `PLAYBACK_TOKEN`. `Get Media Playlist` then
captures `SEGMENT_PATH` for `Get Segment`. Every stream URL carries the playback session ID in
`ps`, then the playback token in `t`. Stream routes authenticate only through the short-lived
`t` playback token embedded in each URL — no bearer header — and segment delivery is
just-in-time, so a first segment fetch may wait a few seconds while a worker produces it.

Requests tagged `manual` or `destructive` intentionally change durable state. Exclude
them from broad collection runs unless that behavior is desired.
The embedded tests are live request-contract checks, not an isolated Maven test suite.
Mutation requests intentionally build on prior requests: choose a fresh `NEW_PROFILE_NAME`,
run `Create Profile`, then run `Set Profile PIN` with the chained `NEW_PROFILE_ID`.

Run the offline profile-selection script checks with
`node --test bruno/tests/profile-selection.test.mjs` from the repository root.
