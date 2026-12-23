# Java and source conventions

## Package boundaries

Follow [Dependency Boundaries](../architecture.adoc#_dependency_boundaries) and
`ArchitectureTest`, including for data loaders and subscription listeners.

- Access repositories only through services from any protocol adapter.
  Services stay independent of GraphQL. Map external DTOs such as TMDB
  responses before entering services or domain.
- Repositories cannot depend on services. Put shared types such as `Seek`,
  `LibraryOperation` and `StoredArtworkRequest` in `domain`. Put an exception thrown
  by a domain type in its own domain package. Domain entities cannot depend on the
  application `exceptions` package.
- Keep `services.artwork` independent of the root `services` package that requests artwork.
- Only `config` wires all layers. Nothing else imports it. Keep `@ConfigurationProperties`
  records and `CanonicalBaseUrl` in `properties`, free of project imports. Put shared
  HTTP helpers such as `AuthCookies` in `web`.

## Types and signatures

- Validate at API boundaries with meaningful custom exceptions. Trust validated inputs
  internally. Return `Optional` for absence. Never return null from a public method.
- Use Lombok `@NonNull` on required record components and parameters instead of
  `Objects.requireNonNull`. Use AssertJ null assertions for required test fixtures
  and resources.
- Prefer records for immutable data, sealed types for closed hierarchies and Lombok
  for boilerplate. Use `@Builder` for domain objects, DTOs and other classes with
  more than two or three fields. Limit constructors, methods, factories and test
  helpers to two or three positional arguments. Accept a built object or return
  a prefilled builder, e.g.
  `StreamSessionFixture.defaultSessionBuilder().registration(registration).build()`.
- Prefer `var` when the type is clear. Preserve known types instead of round-tripping
  through `Object`. Isolate unavoidable unchecked casts at the smallest private
  boundary and document the invariant.
- Use `_` for unused catch and lambda parameters. Prefer `Stream.toList()` for
  unmodifiable results. Use text blocks for multiline test data.

## Flat control flow

- Use guard clauses and early returns. Extract nested conditionals into named methods.
  Aim for one level of indentation inside a method, two at most.
- Use exhaustive `switch` expressions with pattern matching. Deconstruct records when
  switching over sealed types, as in `ProbeTaskCompletion`.
- Leave a blank line after a completed control-flow block when another statement follows.
  Keep `else`, `catch`, `finally`, a `do`/`while` tail and the closing brace adjacent.

## Comments and review

- Explain unusual constraints beside the code. Reserve Javadoc for caller-visible
  contracts. Skip narration of tests or control flow and repetition of ADRs. Only
  comment on code you change. Delete unused code.
- Address review findings and comments defending fragile code with a code change,
  test, ADR or issue. Never respond by adding or lengthening a comment.
  Prefer tests and static enforcement over prose that can drift.
- Limit comments to **three text lines**, including Javadoc tags. Blank lines and lines
  with just one delimiter (`/*`, `/**`, `*/`, `*`, `//`, `///`, YAML `#` or SQL `--`)
  don't count. This applies to Java, YAML and new SQL migrations. Generated code and
  a leading license notice are exempt. See `CommentLimitTest` and `SourceCommentLimitTest`.
