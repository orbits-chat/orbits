# Load test

`./scripts/loadtest.sh` starts a fresh compose stack, seeds users straight into PostgreSQL and runs
`loadtest/` (Kotlin coroutines, binary protobuf) inside the compose network. Knobs: `USERS`, `RAMP_SECONDS`,
`STEADY_SECONDS`, `MESSAGE_INTERVAL_SECONDS`, `READ_DEBOUNCE_SECONDS`, `ORBITS_DB_POOL`.
Optional `WARMUP_SECONDS` (default 0) adds traffic before the measured window. ACK and delivery summaries
classify samples by send time; connection and error totals include warmup. `LOAD_SEED` repeats each user's
random choices, not exact timings or message IDs: clients still wait for ACKs before sending again.

## Scenario

- One workspace with N users. Each user is in one DM (pairs), one 50-member group, and users 1-1000 are also in
  a 1,000-member channel.
- Connections ramp up evenly. Each connection: `Auth`, `ListConversations`, `SubscribePresence` for its group.
- Steady phase: each user sends a message to its DM or group with exponential inter-arrival (mean
  `MESSAGE_INTERVAL_SECONDS`), with `Typing` before 30% of them. User 1 posts to the big channel every 2s. On
  receiving messages, a user marks the conversation read at most every 10s.
- Latency: *ack* = Send to SendResult; *delivery* = send to receipt on another connection (same host clock).

## ORB-28 release-candidate check (2026-12-31)

Candidate `a52c2fc` (includes main `189ccf7`), fresh isolated PostgreSQL 16 and SeaweedFS per run,
loopback on a shared 12-vCPU host. This is a tested workload, **not** a production limit or a WAN SLO.
Use only disposable databases: the generator inserts synthetic users and sessions directly.

- `USERS=1000 RAMP_SECONDS=40 WARMUP_SECONDS=90 STEADY_SECONDS=90 ORBITS_DB_POOL=20`;
  default message mix above, 10 s per-conversation read interval, one synthetic UnifiedPush registration
  per user (fixture added at device insertion, not part of `scripts/loadtest.sh`). No external delivery.
- API 1536 MiB, load generator 2304 MiB, neither CPU-capped. First pass: uncapped DB, 1 GiB.
  Second pass in reverse seed order: DB 1 CPU / 2 GiB to match production limits, not production hardware.
  Different resource requests, scheduling and host load prevent a CPU-only causal comparison.
- Target: both ACK and delivery P50 below 100 ms in each measured window. Times in ms, excluding warmup.

| DB CPU | LOAD_SEED | ACK P50 / P99 | Delivery P50 / P99 | Sends in 90 s |
|---|---:|---:|---:|---:|
| Uncapped | 2801 | 49 / 2153 | 76 / 2253 | 2995 |
| Uncapped | 2802 | 43 / 842 | 58 / 887 | 3002 |
| Uncapped | 2803 | 26 / 2749 | 38 / 2535 | 3009 |
| 1 | 2803 | 41 / 6927 | 66 / 6707 | 2994 |
| 1 | 2802 | 42 / 3109 | 60 / 5963 | 2994 |
| 1 | 2801 | 29 / 2249 | 42 / 1411 | 3008 |

All six runs reached 1,000 ready sockets and passed the median target at about 33 sends/s.
No connection failures, drops or send errors. Including warmup, 36,248 acknowledged messages matched
stored messages and search document counts; all search cursors caught up and the outbox was empty at
final inspection. Observed non-sender deliveries matched the expected aggregate (1,363,232, calculated
from each conversation's last sequence times its member count minus one sender). This does not prove
per-recipient exactly-once delivery. Sampled memory peaks: API 512 MiB, DB 222 MiB, generator 342 MiB.

**Capacity decision:** re-test before exceeding this concurrency, rate or fan-out, or changing the
workspace mix. The proposed P99 checks (ACK ≤1 s, delivery ≤2 s) did not consistently pass. If either
is exceeded repeatedly, investigate DB admission wait, CPU throttling, host pressure and WAL sync before
increasing capacity. Compare a higher DB CPU limit first when throttling and DB wait rise together;
do not assume a larger pool or a sequence redesign will help. Stop ramping on timeouts, dropped sockets,
or growing outbox/index lag. This test excludes real push delivery, long-lived history, attachments,
active agent workloads and encrypted group churn. Recheck on the actual release environment.

## Historical results (2026-12-14)

Single host: 16 cores, 30 GB. Server, PostgreSQL, SeaweedFS **and the load generator share the machine**, so
these numbers are conservative. Server JVM defaults (no heap flags), `ORBITS_DB_POOL=20` unless noted.

| Run | Connections | Messages/s | Deliveries/s | ack p50 / p99 / max | delivery p50 / p99 / max | Errors | Server CPU / RAM peak | PostgreSQL CPU peak |
|---|---|---|---|---|---|---|---|---|
| Target: 1 msg / 30s / user | 10,000 | 333 | 8,700 | 1 / 59 / 324 ms | 1 / 51 / 336 ms | 0 | 6.2 cores / 1.3 GB | 1.2 cores |
| Target, with search indexing and the outbox | 10,000 | 333 | 8,700 | 2 / 134 / 868 ms | 2 / 136 / 986 ms | 0 | 7.4 cores / 1.3 GB | 1.6 cores |
| Stress: 1 msg / 5s / user | 10,000 | 2,000 | 50,000 | 2 / 720 / 1,702 ms | 2 / 728 / 1,744 ms | 0 | 5.6 cores / 1.9 GB | 2.2 cores |
| Stress, pool 50 | 10,000 | 2,000 | 50,000 | 2 / 790 / 2,185 ms | 2 / 784 / 2,259 ms | 0 | 5.6 cores / 2.5 GB | 2.2 cores |

All runs: 10,000/10,000 connected, 0 connect failures, 0 dropped connections, 0 send errors.
Connect + auth + conversation list: p50 2 ms, p99 ~400 ms (the tail is the JVM warming up during the first seconds).

## Historical findings (before ORB-28)

- **Fixed: read receipts in big channels were O(members²).** The first 1,000-user run saw 3.1M `ReadState` pushes in
  30s, 70x the message pushes, from one 1,000-member channel. Read receipts now exist only in conversations of up
  to 50 members (D5); the reader's own devices still sync. Same run afterwards: 0.15M, ack p99 291 -> 49 ms.
- In the first historical 10k run, P99 was under 60 ms. Do not extrapolate this to the release candidate.
- **At 6x the target rate the tail grows to ~0.7 s** while p50 stays at 2 ms and no resource is saturated. A bigger
  DB pool does not help, so the pool is not the bottleneck. Suspects, not yet verified: GC pauses (heap grows to
  2-2.5 GB under default settings), and the co-located load generator handling ~130k pushes/s.
- `ReadState` is still the largest push volume (~8M in the 180s target run) because every 50-member group gets
  receipts. Lowering the threshold or coalescing receipts is the next lever if push volume matters.

## Next steps

- Re-run the stress case with GC logging (`JAVA_OPTS=-Xlog:gc`) and with the load generator on a separate host.
