# Services and concurrency

## Investigate intermittent failures

Establish the cause before dismissing a failure. For a suspected race, identify
the violated guarantee, a realistic trigger and the observable consequence.
Temporary disagreement is acceptable when the system converges without intervention
or unintended effects.

A synthetic reproduction shows possibility. Estimate likelihood and severity before
adding synchronization, counters, flags or protocol fields. For recurring races,
reconsider who owns the state. Explain why the risk warrants extra complexity before
blocking a merge.

## Choose the owner

- Coordinate database rows in [PostgreSQL](persistence.md#atomic-writes-across-instances).
  Limit `MutexFactory` to one instance's state, e.g. sessions in
  `ProducerLifecycleService` and local segment folders in `LocalSegmentStore`.
- For durable probes, db-scheduler owns claiming, heartbeats, recovery and retry timing.
  Keep guarded result publication in the domain repository (ADR 0032).
- Keep `LibraryManagementService` a thin orchestrator. Put scanning, refresh, watcher
  and cleanup behavior in dedicated collaborators such as file processors and event
  listeners. Wire reactions with events instead of adding dependencies.
- Use Methanol over JDK `HttpClient` for outbound HTTP. Use native interceptors for
  caching, retry and throttling (`RetryInterceptor`, `RateLimitingInterceptor`).
  Never introduce alternative HTTP clients (`RestTemplate`, `RestClient`, `WebClient`)
  or custom retry and throttling loops such as a semaphore paired with a sleep.
  Release permits, locks and database connections before backoff to avoid pool exhaustion.

## Take playback locks in order

Playback has four locks:

| Lock | Guards |
| --- | --- |
| Session mutex in `ProducerLifecycleService`, one per `StreamSessionRegistration` | variants, variant switches, removal from the registry |
| Playback session's lock, `PlaybackSession.lock` | its state, live stream sessions, last access |
| Pause lock, the `JobAttemptPauser` monitor | pauses and their evidence |
| `WorkerSessions` monitor | `dispatch`, stops, most questions about job attempts |

One rule covers their order: take another of the four only inside a session mutex, and
never a second session mutex. `PlaybackLock` states the rule and throws before a thread
takes a lock in any other order. A thread may always take a lock again that it holds.

- Take one of the four only in a method that asks `PlaybackLock` first. Two methods of
  `ProducerLifecycleService` take a session mutex. Each of the other three locks has one
  such method. The check knows no lock besides these four.
- `WorkerSessions.dispatchTo` starts a job attempt on a named worker. It takes only the
  `lifecycle` read lock, so it can run beside another dispatch or a stop.
- `RunningJobAttempt` owns a variant's running job attempt, its status and the media
  segments that it stored. Change the job attempt and its status inside the session mutex.
  The owner takes no lock, so an upload reports to it without the mutex. The upload takes
  the pause lock only afterwards, for the pause code.
- A dispatch or a stop can hold the `WorkerSessions` monitor while it sends its command to
  a slow worker. Learn what you need from `WorkerSessions` before you take the pause lock.
- No start, stop or end of a job attempt waits for a segment publication. Keep file work
  out of `ActiveJobAttempt`'s transition lock. Of the job attempt's locks, an upload takes its
  own first.
- Under the playback session's lock, only change memory. `PlaybackSession` returns a
  `NextStep`, which `PlaybackSessionService.carryOut` does after the lock is free.
- Send a job attempt's description with none of the four held, because a slow connection
  can delay the send. A worker's report never sends one on its own thread, because the
  worker's next report waits for that thread. `JobAttemptDescriptionListener` hands the
  news of a report to another thread.
- `WorkerCommands` has one send lock per worker session, which every command to that worker
  takes. Under it, the monitor of `DescribedStreamSession`, one per stream session, covers
  only memory. Read the facts of a description under that monitor, so the last description
  that a worker gets holds the latest facts.
- A new viewer's start can wait for a full worker to make room. `FirstStart` holds none of
  the four, no transaction and no connection while it waits.
- No single lock guards `KnownFailures`. Replace the record in one `compute` of its map.
- `FetchedAudioTrack` publishes its event under a monitor of its own, and the listener
  takes the playback session's lock. Hold none of the four locks when you call it.

## Virtual threads and audit identity

Use virtual threads with `spring.threads.virtual.enabled: true` and close executors
with try-with-resources. Use `Executors.newVirtualThreadPerTaskExecutor()` for request
work outside the packages below. No `@Async`, actor or reactive frameworks.

Scans, refreshes, watcher file changes, artwork and scheduled work record the System
actor. New threads don't inherit that binding. In root `services`, `services.artwork`,
`services.library` and `config`, obtain every thread from `SystemWork`
(`newExecutorRunningAsSystemActor`, `newThreadFactoryRunningAsSystemActor` or
`startThreadRunningAsSystemActor`). Schedulers built from `SchedulerOverridesFactory`
overrides already run as System.

Start system work outside any transaction, including in after-commit callbacks.
`runAsSystemActor` throws `SystemWorkInsideTransactionException` inside one.

## Spring events

Use `ApplicationEventPublisher` to break dependency cycles and decouple independent
reactions such as NATS publishing, session cleanup or orphan removal. Use direct
calls for simple local operations or when a caller needs the result. See
[ADR 0010](https://github.com/streamarr/streamarr-adr/blob/main/adr/0010-spring-application-events.adoc).

| Publisher and intended effect | Listener |
| --- | --- |
| No transaction, synchronous on the same thread | `@EventListener` |
| External side effect only after successful commit | `@TransactionalEventListener(phase = AFTER_COMMIT)` |
| Only a database write that must commit or roll back with the publisher | `@EventListener` joining that transaction, as in `BitrateScanRequester` |

Use records containing only needed values such as IDs or paths. Keep events in
`services.<domain>.events` while all listeners share that domain. Move cross-domain
events to `services.events.<domain>` to keep dependencies acyclic. Test publication
with `CapturingEventPublisher` and invoke listeners directly in tests.

## Configuration and lifecycle

- Use environment variables for secrets, endpoints and connection strings. Use Spring
  profiles for behavioral switches. PostgreSQL, TMDB and the OTel collector must be
  replaceable through configuration. Compose's env files do not populate host Maven.
  Follow [Running the Server](../dev-setup.adoc#_running_the_server) with a trusted
  shell-compatible `.env`.
- Keep processes stateless and local streaming state behind `SegmentStore`,
  `ConnectedWorkers`, `JobAttemptControl` and `JobAttemptPauseCommands` so it can move out
  of process. Preserve fast startup and graceful shutdown. The server closes worker
  sessions. Workers stop FFmpeg and clean up files.
- Stream structured logs through OTel and use readable dev console output.
  Never write application logs to files.
