# JPA and jOOQ: measured alternatives

The evidence behind the [JPA and jOOQ rules](persistence.md#jpa-and-jooq), from experiments
at commit `285015bec7` with Hibernate 7.4.18 and jOOQ 3.21.10. Only the jOOQ read of probe
outcomes was adopted. Measure again after a Hibernate upgrade.

## Sessions keep their entity and its `detach`

`AuthSessionRepositoryCustomImpl.updateSelectionIfLive` writes the row with jOOQ after the
service changed the managed entity. The detach stops Hibernate from writing the row again at
the flush. It also evicts the old copy, so a later read returns the new selection.

Each alternative ran against 102 integration tests of sessions, refresh tokens and lock
order. All 102 pass with the detach.

| Alternative | Result |
| --- | --- |
| No detach | Five tests deadlock. PostgreSQL checks the row's foreign keys again and locks the Account after the session. |
| Change a `toBuilder()` copy, no detach | All pass, but no test covers what breaks. `findById` and `lockById` return the old selection. In one transaction, a selection with the old identity undoes a Household switch. |
| `@Immutable` on `AuthSession`, `UserAccount` and `Profile` | Inserts fail because of the `@Generated` audit columns. With a workaround, changes made through setters are lost without an error, such as the password hash that a login upgrades. |
| Flush before every jOOQ statement | The same five tests deadlock, because the flush writes the changed session first. Flush only where a jOOQ statement needs a row that JPA inserted. |
| `auth_session` completely on jOOQ | All pass, with no detach and no stale session. It changes 17 main and 61 test files and saves no SQL statement. |

## Probe outcomes have no entity

jOOQ wrote the tables, and each read turned the entities into a record. Reading with jOOQ
removed four classes and changed no result. Speed is no reason to repeat this elsewhere,
because a read runs as many statements as before.

## Before you move another table

- **Find every write.** `account::setPasswordHash` doesn't match a search for
  `.setPasswordHash(`.
- **Close test gaps first.** The probe tests missed nine of 112 columns, because their
  fixtures stored 0, false or null there.
- **Keep one snapshot.** A read of several statements needs one REPEATABLE READ transaction.
  Inside a caller's transaction, the caller's isolation applies instead. So read what one
  statement read before, such as an entity graph, in one statement again.
- **Let the caller commit.** An exception that leaves a `@Transactional` repository method
  marks the caller's transaction for rollback. List it in `noRollbackFor` if a service
  catches it.
- **Flush the parents.** jOOQ inserts at once, so a parent row that JPA saved without a flush
  fails the foreign key. Fakes can't show this.
- **Check who reads the failure.** `SetupService.isDuplicateAdminEmail` expects Hibernate's
  `ConstraintViolationException`, which jOOQ doesn't throw. `ConstraintViolationTranslator`
  reads both.
- **Hide secrets.** A record prints all its fields. Override `toString()` if it holds a
  password or PIN hash.
- **Count both.** `HibernateWorkCounter` doesn't count jOOQ statements.

## `UPDATE … RETURNING` instead of a reload

`ProfileAdministrationService` updates with jOOQ and then calls
`findByIdAndReloadFromDatabase` in six places. Returning a small record from the update saves
one statement per call but adds 55 lines in total. Use it where a caller needs a few columns.

## What the projects recommend

Neither project documents a standard way to combine the two.

- Hibernate: [use both, and leave Hibernate where something else fits better](https://github.com/hibernate/hibernate-orm/blob/7.4/documentation/src/main/asciidoc/introduction/Introduction.adoc).
  It [rejected an automatic flush before direct JDBC work](https://hibernate.atlassian.net/browse/HHH-14209).
- jOOQ: [SQL for queries, JPA for object graphs](https://www.jooq.org/doc/3.21/manual/getting-started/jooq-and-jpa/),
  and [run jOOQ queries with jOOQ](https://blog.jooq.org/why-you-should-execute-jooq-queries-with-jooq/)
  unless you need entities.

## Not tested

- `UserAccount`, `Profile` or `Library` completely on jOOQ.
- Hibernate's `StatelessSession`. Spring Data JPA has
  [no stateless repositories yet](https://github.com/spring-projects/spring-data-jpa/issues/4040).
- Several servers, a remote database or production load.
