# Identity and security

## Dependencies and facts

Keep dependencies one-way, as enforced by `ArchitectureTest`.

1. `services.identity` handles Profile selection, Household switching, playback
   gating, Me and refresh composition.
2. `services.authorization` evaluates typed intents with Cedar.
3. `services.auth` owns authentication, sessions, token minting, password and PIN
   verification and throttling.

Derive Profile and Household facts from `UserAccount.householdId`, `householdRole`,
`personalProfileId`, `profile_household_share` and `profile_manager` (ADR 0024).
Evaluate `ProfileSafetyRule` for PIN safety at selection, refresh and the picker.
Never persist its result.

## Authorization decisions (ADR 0025)

- Use `AuthorizationService.decide(identity, intent)` for resource decisions with typed
  payload errors. Use `requireAllowed(identity, intent)` for whole-surface gates with
  top-level `FORBIDDEN`. Only the facade knows `AuthorizationDecider`.
- Callers supply a typed `Intent`. Keep action names, entity construction and authority
  interpretation inside authorization. Only `services.authorization.cedar` imports
  Cedar/JNE. Keep engine actions, checks and contributors package-private.
- Read live ServerAdmin authority from PostgreSQL for the actions requiring it.
  Never put ServerAdmin in tokens. Give an override its own mutation, service method,
  typed intent and Cedar action. Preserve the ordinary path. Name an override
  `administrativelyVerbNoun` end to end. Administrative authority alone does
  not warrant the prefix. Organize resolvers by domain.
- Name requirements and contributors by fact family, e.g. `PROFILE_MANAGEMENT` and
  `ProfileManagementContributor`. Reserve `Facts` for multi-value carriers such as
  `AccountAuthorityFacts`.
- Surface `Failed` as `AUTHORIZATION_UNAVAILABLE`. Log diagnostics internally and
  meter `streamarr.authorization.fail_closed`. Never return diagnostics to clients.
  JaCoCo requires 100% line and branch coverage for the module.

## Content Ceiling (ADR 0015)

- Whatever lists, looks up or plays a title asks `AuthorizationService.contentVisibility`
  for the Profile's policy. Look up one title with `TitleVisibilityService.mayLookUp`.
- A hidden title answers exactly as an id that never existed: same fields, same errors,
  same status. Compare whole answers in the test, as in `RestrictedLookupIT`.
- A subscription asks before each delivery and drops what is hidden. An event about a
  replaced or deleted title carries its `formerCertifications`, so a Profile that saw the
  title still learns that it left. See `TitleVisibilityService.mayLearnOfChange`.
- Take a media file from `TitleVisibilityService.findStartableFile` before the server
  creates a stream session, and before it ends one to replace it. Never ask in a playlist,
  segment or direct play request: a running stream plays to its end.
- `TitleSurfaceTest` fails when a data fetcher or media endpoint skips the policy. Add an
  entry to its lists only when the reason above the list holds.

## Credential checks

Every check goes through `CredentialAttemptGate.attempt` (ADR 0028). Under a
transaction-scoped advisory lock keyed by target, `JooqCredentialAttemptRepository`
reserves a `credential_attempt` row. Run the verifier outside any transaction, then
complete the row. All instances share one limit. Never add a per-instance throttle.
The recorded IP is observational only.

Use Spring/Jackson's `String` or `CharSequence` boundary. Never convert just one
layer to `char[]` or `byte[]` for erasure while immutable copies remain. Revisit
[ADR 0016](https://github.com/streamarr/streamarr-adr/blob/main/adr/0016-authentication-mechanisms-and-session-security.adoc)
before changing the pipeline. Mutable buffers require boundary, validation and hashing
APIs that avoid immutable copies and clear every owned buffer.
