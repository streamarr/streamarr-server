# Persistence

## JPA and jOOQ

- Use Spring Data JPA for CRUD and derived methods for simple queries. For complex
  queries and conflict handling, inject `DSLContext` into a Spring Data fragment named
  `{Repository}CustomImpl` implementing `{Repository}Custom`. Use the jOOQ DSL for SQL.
  No string SQL, `@Query` JPQL or optimistic locking with `@Version`.
- For entity reads build with jOOQ and execute via `JooqQueryHelper.nativeQuery(…)`
  so JPA maps the entities. Execute writes directly with jOOQ and map returned records
  manually.
- **Stale managed entities** — within one transaction, never rely on a JPA reread
  to refresh an entity loaded before a jOOQ write or concurrent update. Even a native
  entity query reuses Hibernate's managed copy. Fetch the deciding scalar with jOOQ
  first (as in `RefreshTokenRepositoryCustom.findSessionIdByDigest`) or explicitly
  refresh the managed entity with `em.refresh()`.
  Cover races as in `RefreshRotationConcurrencyIT` and `RefreshRevocationRaceIT`.
- For [keyset pagination](api.md#pagination-adr-0014), page in SQL through `Keyset`.

## Entity equality

`BaseAuditableEntity` compares by non-null id (`Review`). Business keys override this:
`MediaFile` uses `filepathUri`, while `Genre`, `Person` and `Company` use `sourceId`.
An instance always equals itself. Distinct instances require the same runtime class
and a non-null matching key. Use `getClass().hashCode()` so key assignment leaves
the hash stable. The corresponding entity tests specify these contracts.

## Atomic writes across instances

- Prefer one statement. Put the condition in the upsert or delete. A Java check
  followed by a write races unless a unique constraint settles the conflict.
  Use `ON CONFLICT DO NOTHING` for idempotence or `DO UPDATE ... WHERE` to guard state
  transitions. Use affected-row counts to drive side effects such as events.
  See `GenreRepositoryCustomImpl` and `SessionProgressRepositoryCustomImpl`.
- Key shared creates by a unique constraint, e.g. a media file's path or an item's
  TMDB id within its library. Insert with `ON CONFLICT DO NOTHING`, then read the
  stored row (`MediaFileRepositoryCustom.insertIfAbsent`). For multi-row creates
  use a separate transaction and recover the stored row on
  `DataIntegrityViolationException` (`UniqueRows.createOrUseStored`). Call metadata
  providers before starting the transaction or acquiring locks.
- For a short multi-statement mutation without a stable row to lock, use
  `repositories.PostgresTransactionLocks` inside a repository implementation.
  Expose the atomic operation to services through the repository contract.

### Advisory lock protocol

1. Establish the transaction in the caller. Before numeric `lock` calls, set the
   bound using `limitLockWait`. Numeric calls preserve the existing timeout.
   `lockNormalizedKey` sets its supplied timeout before locking. This transaction-local
   timeout also bounds subsequent row-lock waits.
2. Take advisory locks before row locks. Preserve the key, normalization and lock
   order across every writer, including during refactors. Keep external calls, file I/O
   and retry backoff outside the transaction.
3. Prove contention behavior with real PostgreSQL integration tests. See
   [ADR 0031](https://github.com/streamarr/streamarr-adr/blob/main/adr/0031-transaction-scoped-artwork-replacement-locking.adoc).

### Lock order of the identity rows

Two transactions that take the same rows in a different order can end with
`deadlock detected`. A transaction that writes identity rows locks them in this order:

1. Advisory locks
2. Profiles
3. Accounts
4. Households
5. Account invitations, then password reset codes, then ProfileManager invitations
6. ProfileManagers, then Profile shares
7. Device registrations
8. Sessions, then their refresh tokens
9. Household guards in one statement, then `server_bootstrap`

Rules for the next writer:

- Lock several rows of one table in one statement with `ORDER BY` the id. Take the
  strongest lock you need at once, because a later upgrade can deadlock.
- Lock early what a later statement locks for you. A foreign key check locks the parent
  row. A delete locks the rows that it cascades to or clears. The deferred checks lock
  Household guards at commit, one event at a time.
- Hold the Profile before you write its ProfileManagers, their invitations or its shares.
- Lock first, then read what you decide on. The guards keep the Profiles that are
  available in a Household unchanged, so read those after you hold the guards.
- Write a row once in a transaction. PostgreSQL checks every foreign key again when it
  updates a row that the same transaction wrote, and so locks the parents late.
  `AuthSessionRepositoryCustomImpl.updateSelectionIfLive` detaches the entity for this.
- Test each pair of writers in both arrival orders with `WriterRace`
  (`AccountRemovalLockOrderIT`, `PasswordChangeLockOrderIT`).

`UserAccountRepositoryCustomImpl.lockForDeletion` shows the whole order. Profile selection,
password change, Account transfer, Account deletion, language preferences and the issue
of a LINK invitation follow it. An Account transfer that ends access still revokes Devices
after it locked sessions.

These writers do not follow it yet. Two of them, or one of them and a writer above, can
still deadlock:

- Household deletion, which locks the Household first
- Profile deletion, administrative Profile deletion and Profile transfer
- Disabling, enabling and renaming an Account, and granting and revoking ServerAdmin
- Accepting an Account invitation, except that a LINK acceptance locks the Profile first
  and the guards after the shares
- Inviting, accepting, granting and removing a ProfileManager, and Profile policy changes
- Ending a Profile share
- Issuing and redeeming a password reset code
- Sign-out, Device pairing, Device revocation and the ESN block

## Flyway and audit columns

1. Choose a version above the base branch's highest. Use `V<digits>__<description>.sql`
   under `src/main/resources/db/migration` or `.java` under `src/main/java/db/migration`
   for data transforms. Recheck against `main` before merging and renumber if taken.
   See the [CI check](../../.github/actions/flyway-migration-order.py).
2. For a representation change, first round-trip test one codec that defines encoding
   and decoding, then migrate callers.
3. Run every audited write in a read-write Spring transaction that sets the actor
   when the transaction begins. The `fill_audit_columns` trigger (V079) rejects writes
   without an actor. Let it populate `created_by`, `created_on`, `last_modified_by`
   and `last_modified_on`. Attach it to new audited tables (`AuditColumnCatalogIT`).
   Before writing audited rows in a migration, run
   `set_config('streamarr.actor_id', '<System actor id>', true)`.
4. Follow [jOOQ regeneration](../dev-setup.adoc#_jooq_code_regeneration) with local
   PostgreSQL. `./mvnw generate-sources -Pgenerate-jooq-code` migrates it and updates
   `src/main/java/com/streamarr/server/jooq/generated`. Include those changes in the migration commit.
