# ott — ESR TP2 OTT streaming overlay

Source of truth for agents working in `ott/`. Read `context/assignment.md`
before any mission-relevant change.

## Git Workflow
When making changes/edits, ALWAYS follow this process:
0. Ensure that we are under a git directory. If not, do not continue.
1. Ensure the current branch is committed. If not, do not continue
   until the user has committed and pushed the changes.
2. Create a new git workspace before named: agent/<short-task-name>
3. Never commit directly to main or master.
4. Never leave the working tree dirty between tasks.


## Project

- Course: Engenharia de Serviços em Rede (ESR), MEI, Universidade do Minho, 2026/27.
- Assignment: TP2 — OTT multimedia delivery over an application-level overlay.
- Group: PL36.
- Stack: Java 21 + Maven, Jackson YAML. Testbed: CORE emulator.
- Deliverables: working prototype plus an LNCS report (see `context/rubric.md`).

## Mission

Build one program (`ott`) that:

- is both client and server on a predefined port, full-duplex;
- joins the overlay through a bootstrapper (or a known peer);
- keeps at least X neighbour connections alive (X is a design choice, e.g. 3);
- keeps a per-flow routing entry `(Flow, Cost, Origin, Destinations, State)`;
- forwards and replicates stream data according to that entry;
- supports at least 2 servers, each serving at least 2 distinct streams;
- chooses routes from network metrics (hop count, delay, bandwidth, ...).

## Non-negotiable grading requirements

The report and the live demo must show:

- dynamic node join and leave;
- alternative routes when a node or link fails;
- multiple simultaneous clients;
- routes that are monitored and updated dynamically as conditions change.

## Project map

| Path | Role |
|------|------|
| `src/main/java/dev/pl36/Main.java` | Single deployable program. `ott <node_id> <scenario.yaml>` builds and prints the local routing table; `ott roles <scenario.yaml>` prints one `id role ip_addr` line per node (sorted by id — the deploy script consumes it); `ott server [--video file]... [--flow id]... [--fps n] [--control port] [--dest host:port]` owns flows (id = video file name) and answers WANT_FLOW on the TCP control port, `--dest` being a test-only push override; `ott client [--listen port] [--server host:port] [--want flow]... [--flow flow]...` requests flows by name and logs every frame/gap (`--want` aliases `--flow`); server and client modes also accept `--node-id <id> --scenario <file>` (both or neither) to join the routing overlay as that scenario node — and then EVERYTHING rides the overlay (M3): the flows are announced (FlowRegistry), activations travel upstream (FlowForwarder), the server's sources stream down the per-server trees, clients receive on the scenario data port; the standalone flags serve the direct path used without `--node-id`. Streaming defaults (control 127.0.0.1:25001, push dest 127.0.0.1:25000, `resorces/movie.Mjpeg`, flow `movie.Mjpeg`, 10 fps, listen 25000) are overridable by flags. Every timer of the program is additionally configurable through `OTT_*` env vars, read once at startup by `OttConfig` (composition of `routing/RoutingConfig` and `net/MessengerConfig`; startup prints the effective config to stderr) and documented in the CLI help (`ott` with no arguments); the defaults ship in the root `docker-compose.yml`. |
| `src/main/java/dev/pl36/FlowRegistry.java` | The flow→server registry of one overlay node: its own served flows plus what ANNOUNCE state transfer taught it. Every routing period each node re-advertises its FULL view to its alive neighbours (idempotent, no flood, no dedup ids); a claim is trusted only from the neighbour the node routes through towards the claimed owner (reverse-path — echoes and sideways claims die), so a dead server's flows vanish once its routes clear. |
| `src/main/java/dev/pl36/FlowForwarder.java` | The M3 data plane's state machine: per-flow links `{owner, Destinations}` with the assignment's entry `{ Flow, Cost, Origin, Destinations, State }` derived LIVE from the routing table (Origin = current parent, so a reroute moves it). Activations (WantFlow/LeaveFlow) travel hop-by-hop upstream, refreshed every period by the client (the self-healing); frames forward to Destinations minus the arrival neighbour (one copy per link, per-hop logs); the server's sources idle-pause when destinationless and resume the same sequence on repair; an interest sweep (`OTT_FLOW_INTEREST_TIMEOUT_MILLIS`) cascades leaves for reroute-orphaned state. |
| `src/main/java/dev/pl36/FlowAdvert.java`, `FlowAdvertCodec.java`, `WantFlow.java`, `LeaveFlow.java` | The flow layer's overlay records and their wire forms: `FlowAdvert` (full flow→owner map, the ANNOUNCE payload — flat JSON) and the activation pair (WANT_FLOW/LEAVE_FLOW with the flow id in the envelope's flowId field). Encoded/decoded by `ControlMessengerOverlayTransport`, delivered through `RoutingNode.setFlowLayerListener`. |
| `src/main/java/dev/pl36/FlowDispatcher.java` | The per-flow dispatcher of the STANDALONE server mode (no `--node-id`): keeps one `FlowEntry` per flow, resolves WANT_FLOW on the direct TCP control port to `Origin = LOCAL` with plural Destinations, dedups by messageId, and runs one `StreamSource` per flow over the direct `UdpDataChannel`. The overlay path uses `FlowForwarder` instead. |
| `src/main/java/dev/pl36/scenario/` | `Scenario`, `ScenarioParser`, `Node` (with `NodeRole role`: `server`/`client`/`relay`, lowercase-only, omitted = `relay`), `Neighbor`, `InvalidScenarioException`, `ParseScenarioDemo`. Strict YAML parsing and validation (missing keys rejected via per-property `required = true`). |
| `src/main/java/dev/pl36/routing/RoutingTable.java` | Per-process view: the local node plus its direct neighbours. |
| `src/main/java/dev/pl36/FlowEntry.java` | One per-flow entry `{ Flow, Cost, Origin, Destinations, State }` of the flow layer at the composition root; `Origin = LOCAL` on the owning node. The routing package stores per-server `RouteEntry` records instead — this one is the per-flow projection. |
| `src/main/java/dev/pl36/net/` | Shared seams of the overlay: `ControlMessage`/`MessageType`/`WireCodec` (TCP control wire format, incl. WANT_FLOW/LEAVE_FLOW/ANNOUNCE), `DataPacketHeader` (UDP packet layout), `LoopbackMessenger` in-JVM fake, `UdpDataTransport` per-hop UDP `DataChannel` of overlay-connected modes (scenario neighbours, sender attribution by IP, link-up gated), `UdpDataChannel` direct-mode UDP `DataChannel` (peers addable at runtime), `TcpControlLink` minimal real TCP `ControlMessenger` (one-shot, WireCodec-framed). |
| `src/main/java/dev/pl36/net/api/` | Transport contracts consumed by the routing and streaming layers: `ControlMessenger`/`DataChannel` and their listener interfaces. Implementations live in `net/`. |
| `src/main/java/dev/pl36/streaming/` | ProgEx extraction (see `docs/ProgEx/`): `MjpegVideoStream` (movie.Mjpeg frame reader), `StreamSource`/`StreamSink` (numbered frames over `DataChannel` via `DataPacketHeader`, gap-tolerant; source destinations may be a live supplier), `FrameHandler`/`ConsoleFrameHandler`, `StreamingLoopbackDemo` in-JVM demo. |
| `resorces/cenario1.yaml`, `resorces/cenario2.yaml`, `resorces/cenario3.yaml` | Test scenarios, all with explicit `role` fields (scenario 3 has two servers, ids 1 and 6; see `context/scenarios.md`). |
| `resorces/cenario1-localhost.yaml` … `cenario3-localhost.yaml` | Same scenarios on one host: node id x → `127.0.0.(x+1)/8`, overlay port 5000/5001/5002, roles inherited; driven by the deploy script. |
| `scripts/localhost-demo.sh` | Deploy script for one laptop: `up/start/down/stop/kill/status/roles/logs` per scenario, roles read from the YAML via `ott roles`; run dir `/tmp/ott-localhost/<n>/`. Every node joins the routing overlay AND streams over it (M3): relays in node mode, servers/clients via `--node-id <id> --scenario <yaml>` (servers anchor their own trees, clients join as leaves and receive their frames through them; per-flow entry changes, per-hop forwards and frame/gap lines are the demo evidence); `stop` is graceful, `kill` abrupt; every start pre-checks its port (clear error naming the holder instead of a BindException) and every `down` also sweeps orphaned node processes of this checkout that no pid file records. Header of the script documents the port scheme; the 8-case runbook lives in `context/scenarios.md`. |
| `scripts/ott.sh` | The `ott` launcher behind the alias: resolves the checkout from its own location (so a copy deployed into the CORE container at `/volume/tp2/ott` works the same), requires an existing `target/classes`, builds the dependency-classpath file on demand (`CLASSPATH_FILE`, default `target/ott-cp.txt`), then `exec`s `java dev.pl36.Main` from the checkout dir. The alias lives in the host `~/.bashrc` and, guarded on the deployment copy existing, in the repo `./.bashrc` mounted into the container. |
| `resorces/movie.Mjpeg`, `resorces/movie2.Mjpeg` … `movie4.Mjpeg` | Test videos copied from `docs/ProgEx/` (500 MJPEG frames each); the 2-servers x 2-streams demo uses 4 distinct flow ids. |
| `pom.xml` | Java 21, Jackson YAML, no wrapper and no shade/exec plugin. |

`resorces/` is misspelled on purpose (historical). Do not rename it silently:
the typo appears in code, docs and run commands.

## Build and run

There is no Maven wrapper (`mvnw`) and `.mvn/` is empty. Build on the host:

```sh
cd ott
mvn package
```

The `ott` alias (installed in `~/.bashrc` on the dev machine; `scripts/ott.sh`
behind it) launches the program without the classpath incantation:

```sh
ott roles resorces/cenario1.yaml    # anywhere in the shell
ott server --video resorces/movie.Mjpeg
```

The produced JAR has no dependencies bundled. Run one process per overlay node
with an explicit classpath:

```sh
mvn dependency:build-classpath -Dmdep.outputFile=/tmp/ott-cp.txt
java -cp "target/classes:$(cat /tmp/ott-cp.txt)" dev.pl36.Main \
     <node_id> resorces/cenario1.yaml
```

Streaming demo (localhost). Request/pull mode — start the server first, then
the clients; each client sends WANT_FLOW on the server's control port
(default 127.0.0.1:25001) and receives its flows on its UDP listen port:

```sh
java -cp "target/classes:$(cat /tmp/ott-cp.txt)" dev.pl36.streaming.StreamingLoopbackDemo   # in-JVM, no sockets
java -cp "target/classes:$(cat /tmp/ott-cp.txt)" dev.pl36.Main server \
     --video resorces/movie.Mjpeg --video resorces/movie2.Mjpeg --control 25001              # terminal 1
java -cp "target/classes:$(cat /tmp/ott-cp.txt)" dev.pl36.Main client --listen 25010 \
     --server 127.0.0.1:25001 --want movie.Mjpeg --want movie2.Mjpeg                          # terminal 2
```

Test-only push override (old one-shot behaviour; start the client first —
the server fires UDP immediately):

```sh
java -cp "target/classes:$(cat /tmp/ott-cp.txt)" dev.pl36.Main client --listen 25000          # terminal 1
java -cp "target/classes:$(cat /tmp/ott-cp.txt)" dev.pl36.Main server --dest 127.0.0.1:25000 # terminal 2
```

Whole-scenario runs (servers, clients, relay parse checks, one node at a time)
are scripted instead of hand-typed:

```sh
scripts/localhost-demo.sh up 1     # scenario 1 on 127.0.0.1 (roles from the YAML)
scripts/localhost-demo.sh logs 1   # frame evidence (per node; Ctrl-C stops the tail only)
scripts/localhost-demo.sh down 1   # stop the scenario, logs are kept
```

The 8-case matrix runbook is in `context/scenarios.md`; full command reference
in the header of the script itself.

## CORE workflow

Run these from the repository root (the parent of `ott/`):

```sh
docker compose build core   # build the emulator image
./xubuncore                 # start container + core-gui (default)
./xubuncore -s              # start container + shell
./xubuncore -w              # start container + Wireshark
./xubuncore -d              # stop and remove the container
```

- `./volume` on the host is mounted at `/volume` in the container. The TP2
  space is `volume/tp2/`, which contains `tp2-underlay.xml`.
- `./topologies` is mounted at `/root/.coregui/xmls/topologies`.

## Coding conventions

- Prefer wide, descriptive names over abbreviations.
- Every public type and method gets a comment stating purpose, invariants and
  failure modes.
- Prefer the simplest design that satisfies the assignment; discuss
  alternatives in the report instead of building them.
- Keep changes consistent with the existing package layout and record style.

## Context files

- `context/assignment.md` — full assignment breakdown, requirements, stages.
- `context/scenarios.md` — test scenarios and their YAML mappings.
- `context/rubric.md` — grading weights, report structure, submission naming.
