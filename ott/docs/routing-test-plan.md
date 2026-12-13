# Routing test plan — enforcing tlaplus/spec.tla

The executable acceptance criteria for the routing workstream, fixed
before implementation. The implementation session lands the seams,
writes these tests red, and implements until green; the TLC checks
(`tlaplus/MC_3nodes`, `MC_4nodes`) remain the spec-side gate and are
unaffected by any of this.

Two standing rules:

1. **The oracle is test-only.** `RoutingOracle` (the Java port of the
   spec's MinDist/BestPaths layer) judges the implementation; the
   algorithm computes distributedly. No `src/main` code may import it —
   otherwise we would have implemented a central Dijkstra and proved
   nothing about the distributed algorithm.
2. **No wall clock, no sockets.** Everything runs on `FakeClock` and
   in-JVM fakes: deterministic, fast, and convergence bounds are exact
   (no flaky sleeps). Real-TCP smoke stays with `scripts/localhost-demo.sh`.

Tests live in `dev.pl36.routing` (JUnit 5, plain assertions — no new
dependencies). Class names below are indicative; the cases and
assertions are the contract.

## Constants (from the seam sketch, overridable per test)

| Constant | Start value | Spec counterpart |
|---|---|---|
| FLOOD_PERIOD_MILLIS (= heartbeat period) | 500 | Fairness: LearnPath fires every period |
| LIVENESS_TIMEOUT_MILLIS | 2000 | KillNode detection (silence ⇒ down) |
| EWMA alpha | 0.3 | — |
| Link cost | smoothed one-way latency in µs (RTT/2), min 1; default 1000 µs until first sample | weights (positive); WeightRange {1,2,3} stays the spec's abstract model |

## Fixtures

- **LINE3** — edges 1-2, 2-3, weights 1, server 3 (= `MC_3nodes`; TLC-verified answers).
- **SQUARE4** — square 1-2, 2-4, 4-3, 3-1, weights 1, server 4 (= `MC_4nodes`; genuine tie at node 1).
- **FIVES2** — servers 1 and 5, edges 1-2, 2-3, 3-4, 4-5, 2-4 (two servers; branching at node 2 exercises Destinations).
- **cenario1-3(-localhost).yaml** via `ScenarioParser` — full-stack smoke only.

## Property → obligation → test group

| spec.tla | obligation in code | group |
|---|---|---|
| TypeOK | stored entries structurally well-formed | G2 |
| ValidPaths (always) | every stored path is empty or simple, self-rooted, ends at its origin server — checked after EVERY event, not only at the end | G2, continuously in G6/G7 |
| MinDist / BestPaths | Java oracle validated against TLC answers | G1 |
| tie-break `s[2]` | min weight, then smallest offering pid, deterministic | G1, G3, G6 |
| LearnPath (replace) | full recompute, never min(old,new) | G3, G6 |
| KillNode | GOODBYE/EOF = instant down; silence = down at timeout | G4, G6 |
| JoinNode (fresh) | rejoins empty; learns within bound | G4, G6 |
| EdgeFault / HealEdge | measured latency rise/fall moves the µs cost monotonically; reset on reconnect | G5, G6 |
| Fairness | the timer fires every period, unconditionally | G8 |
| Mensagens | loss/reorder/duplication delay learning, never corrupt it | G7 |
| PostCondition / Property | convergence after the last fault, within the documented bound | G6 |
| per-server index refinement | one path per (node, server); Destinations = reverse-path children | G9 |
| nodeFaults / edgeFaults | **no counterpart** — TLC artifacts only, never code or tests | — |

## Infrastructure (land first, src/test)

- **FakeClock** — deterministic virtual time; `advanceTo(millis)` fires
  due tasks in registration order; periodic tasks reschedule themselves.
  The test loop asserts the always-invariants after every tick.
- **FakeTransport** — per-neighbour in-JVM delivery (LoopbackMessenger
  style) with per-link drop probability / extra delay / duplication
  (seeded RNG); emits HELLO/GOODBYE/EOF-equivalent events to the
  liveness seam.
- **RoutingOracle** — pure functions over (topology, weights, alive):
  `minDist(n, server)`, `bestPaths(n, server)`, `pathWeight(path)`.
  Anchored to the spec by G1 using the same graphs TLC verified.

## Groups and cases

### G1 RoutingOracleTest — the judge must be right first
- line distances: LINE3 → minDist(1)=2, best(1) = <<1,2,3>>
- tie-break picks the smallest pid: SQUARE4 → best(1) = <<1,2,4>>
- weight fault reroutes: SQUARE4 with edge {1,2} at weight 3 → best(1) = <<1,3,4>>
- dead server ⇒ no route everywhere (the PostCondition Infinity branch)
- pathWeight sums current weights; non-edges and repeated nodes rejected

### G2 FlowTableTest — the store upholds ValidPaths/TypeOK
- never stores a path that does not start at self, repeats a node, uses a non-edge, or does not end at its origin server
- "no route" (empty) round-trips through recomputes
- per-server entries are isolated

### G3 RouteComputerTest — the LearnPath step (unit)
- min weight across alive neighbours' latest adverts
- tie → smallest offering pid
- replace, not min: a worse new advert beats a better old path (the old is dropped)
- no candidates ⇒ no route
- stale interior (a dead node inside a neighbour's advert) may be adopted — interior liveness is unobservable — and is dropped within one round of the upstream recompute (the documented cascade)

### G4 LivenessServiceTest — failure detection
- GOODBYE ⇒ down the same tick (Reason.GOODBYE, one event)
- connection lost ⇒ down immediately (Reason.CONNECTION_LOST)
- timeout boundary: alive at t+TIMEOUT−1, down at t+TIMEOUT (Reason.TIMEOUT)
- any control message refreshes (ping, echo, advert, WANT_FLOW)
- up again ⇒ fresh: nothing known about its routes until its adverts arrive

### G5 LatencyCostServiceTest — costs from RTT samples (µs, no buckets)
- default cost 1000 µs until the first sample (configurable)
- cost = smoothed one-way latency in µs (RTT/2): RTT 20 ms ⇒ cost 10 000
- sensitivity: +2 µs RTT ⇒ +1 µs one-way ⇒ cost changes — every µs counts (CORE demo)
- clamp: RTT ~0 ⇒ cost 1 (a link is never free)
- one 500 ms outlier among 20 ms samples moves the cost only by its EWMA share (α·spike), never the full spike
- reset to default on reconnect

### G6 ConvergenceIntegrationTest — the property tests (FakeClock)
Every scenario asserts TypeOK/ValidPaths after each tick, then
PostCondition for all nodes by the bound:

    last fault + LIVENESS_TIMEOUT_MILLIS + (diameter+1) × FLOOD_PERIOD_MILLIS

- cold start converges (LINE3, SQUARE4)
- server death (silent crash) ⇒ every grey reports no route within bound — **the count-to-infinity regression: min(old,new) designs never pass**
- rejoin fresh ⇒ routes restored within bound
- latency fault ⇒ route switches to the alternative; the old next-hop is no longer used
- latency restore ⇒ the original route returns
- relay death ⇒ both sides reroute around it within bound
- two servers are independent: killing server A leaves B's routes untouched (and A-owned flows report no route)
- the SQUARE4 tie converges to the pid-tie path

### G7 MessageRobustnessTest — the Mensagens bullet, via FakeTransport faults
- 30% advert loss ⇒ still converges (allow a couple of extra periods), invariants hold every tick
- reordering ⇒ transient older paths allowed, final state correct, never a malformed entry
- duplicated advert ⇒ idempotent no-op
- deliberately NO messageId-dedup tests: state-transfer adverts carry no message ids (divergence from the assignment's Strategy-1 flooding form, person-b's M1 mechanics included — the tradeoff is report material)

### G8 PeriodicityTest — Fairness
- with zero events, LearnPath ticks every period for every node (unconditional timer)
- after convergence, one more period changes nothing (fixed point = the spec's stuttering steps)

### G9 ReversePathTreeTest — FlowEntry mapping (per-server refinement)
- branching relay's Destinations = both children (each child's advert has the relay as `s[2]`); Origin = parent; one copy per shared link (the assignment's O2 example)
- the parent of a node = `s[2]` of its own path
- after a relay dies, children re-root and Destinations re-shape within bound

## Negative space — regressions this suite exists to catch

- improvement-only updates (count-to-infinity): killed by G6 server-death
- event-only routing (no timer): killed by G8 plus the staleness cases
- arbitrary tie-breaks: pinned by G1/G6
- cost flapping on measurement noise: damped by G5's EWMA (no deadband — on CORE delays are exact, so small real changes must stay visible)

(The rejected min(old,new) rationale lives in spec.tla's LearnPath
comment; `docs/routing_specification.txt` is its superseded tombstone.)

## Rubric mapping

- dynamic join/leave ⇒ G6 rejoin / server-death
- alternative routes on failure ⇒ G6 relay-death, latency fault
- routes monitored and updated dynamically ⇒ G6 latency fault/restore, G8
- multiple simultaneous clients ⇒ G9 multi-child Destinations; G6 two servers (matrix case 8)
- professor's CORE test (latency switch / restore / kill) ⇒ G6 latency fault, latency restore, relay death

## Definition of done (implementation session)

1. All groups green under `mvn test`; existing transport/streaming tests still green.
2. TLC checks still green (spec untouched).
3. The real-TCP smoke (`scripts/localhost-demo.sh up 1`) still runs against
   the new stack.
