# API contracts

Breaking changes are acceptable while Streamarr is in pre-production.
Evolve contracts in place and update development clients.
Skip compatibility adapters and versioned mutations solely for older development clients.
Define supported-client compatibility before production deployment.

Use GraphQL for new application operations. Maintain the existing REST endpoints and
their generated contract. Keep transport experiments on spike branches and business
logic in protocol-independent services.

## GraphQL (Netflix DGS)

- Start with `.graphqls` under `src/main/resources/schema/`. Keep production code free
  of inline GraphQL and leave GraphiQL and introspection disabled.
- Resolve associations with `@DgsData(parentType = …)`. Batch list-valued fields via
  `@DgsDataLoader` with `MappedBatchLoader` as for images to avoid N+1 reads.
- Library scan and refresh mutations return immediately. Dispatch through
  [SystemWork](services.md#virtual-threads-and-audit-identity).
- For subscriptions see [GraphQL subscriptions](../graphql-subscriptions.adoc).

## Pagination (ADR 0014)

1. Put shared order, seek, position and row types in `domain.pagination`. Implement
   `services.pagination.PagedList` with the order and rows beyond a position. Delegate
   limits, page flags, removed positions, over-fetching and reverse handling to `Pager`.
   Skip per-list anchor lookups.
2. Page in SQL through `repositories.Keyset`. No OFFSET, in-memory sorting or slicing.
   Fetch facts beyond a page in a second small query and keep the rule in one place,
   as in `IdentityQueryService.selectableProfiles` and `ProfileSafetyRule`.
3. Build Relay connections with `RelayConnectionAdapter` over `services.pagination.ListPage`
   and `domain.pagination.Row`. Encode and decode only through `PositionCursorCodec`
   scoped by `ListIdentity`.
4. Extend `PagedListContract` for each list's integration test. Every client cursor must
   decode or fail with `INVALID_CURSOR`. Test each decoder with `MalformedCursors`.

## REST and OpenAPI

Change the controller or its records, then refresh the OpenAPI 3.1 document clients
generate types from. Springdoc serves `/v3/api-docs` only in dev and test.

```sh
./mvnw -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true -Dit.test=OpenApiContractIT -Dopenapi.update=true verify
```

Review the generated `docs/openapi.json` diff. Normal verification runs
`OpenApiContractIT` without the update flag and fails on drift.

## Protobuf

Keep `.proto` files comment-free (`WorkerContractCommentTest`). Express meaning with
names, types, `optional`, `oneof` and enums. Record decisions in ADRs or issues.
Use the [contract publishing workflow](../dev-setup.adoc#_protobuf_contracts) for
`src/main/protobuf`.
