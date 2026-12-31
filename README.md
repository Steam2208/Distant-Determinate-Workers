# Distributed LOD prototype

Local trusted-worker experiment for Minecraft 1.21.1 / NeoForge 21.1.264 / DH 3.5.0.

**Fresh checkout:** see [DEVELOPMENT.md](DEVELOPMENT.md) for Java/Gradle requirements,
where to place the separately obtained DH JAR, and how to explicitly select the
0.2.0 interactive launcher. Source and documentation only; worlds, dependencies and local build
evidence are intentionally excluded from Git. Project code is MIT-licensed.

The original game instance, mods and saves are not modified. All generated worlds live under `lab/`.

## Current source iteration: 0.2.0 — dynamic lab, inactive by default

See [the 0.2.0 report](ITERATION_02_RU.md) for dynamic planning, cache/delivery limits and remaining gaps. A packaged four-process 0.2.0 game run confirmed live exchange and four fresh imports after viewer movement; **large vertical terrain walls remain visible and unresolved**. Results and limitations are in [the dynamic interactive report](DYNAMIC_LAB_RU.md). Use `tools/run_interactive.py --version 0.2.0` to explicitly select the dynamic lab; the default is still historical 0.1.2, whose run is recorded in [the earlier interactive report](INTERACTIVE_LAB_RU.md). The historical commands below are not a fresh 0.2.0 integration fixture.

## Historical iteration: 0.1.1 — inactive by default

The mod entry point now leaves experimental behavior disabled unless explicitly opted into a disposable lab. Without activation it registers no lab payload handlers or game-event listeners, schedules no lab work, and makes no lab DH-setting overrides. DH itself still operates normally; this is not a claim that Minecraft/DH perform no writes.

Activation requires **all** of the following:

- JVM properties `-Ddlod.lab=true` and `-Ddlod.role=coordinator|worker|client` (choose one role).
- The matching distribution: `client` on a graphical client; `coordinator`/`worker` on a dedicated server.
- A regular, non-symlink `dlod-lab.marker` in the game directory, containing exactly `distributed-lod-lab-v1:<role>` apart from surrounding whitespace, at most 128 bytes.
- For the headless worker and a contributing client: `-Ddlod.mailbox=<stand>/mailbox`, a normalized lexical sibling path to the game directory. A contributing client additionally requires `-Ddlod.worker=true`.

`tools/prepare_lab.py` creates the role-specific markers without replacing existing conflicting markers; development run configurations explicitly supply the properties. The marker prevents accidental activation, **not malicious use**, and does not establish that a world is disposable. Enabled lab behavior still enforces the fixed seed, overrides DH settings, and teleports coordinator players.

Build checks passed (26 activation, 9 protocol, 5 DH merge checks). Real development dedicated-server smoke runs passed both inactive and explicit-coordinator modes. **Packaged-JAR production-server tests subsequently passed** inactive, coordinator, and headless-worker modes; the worker generated one real chunk. See [the packaged installation report](PACKAGED_TEST_RU.md). All owned test servers shut down cleanly. The four-JVM batch below belongs to **0.1.0**, not a rerun on 0.1.1. Graphical-client installation and the complete packaged client/server flow remain untested. Inactive mode is not a guarantee of network/mod-list interoperability with an active lab or an unmodified server.

See [the 0.1.1 iteration report](ITERATION_01_RU.md) for evidence and remaining limits. Keep the artifact out of the main game instance; this is still an experimental project.

## Intended first experiment

- One coordinator server bound to loopback.
- Client A receives an explicit task and hands it to a separate headless worker JVM via a local mailbox.
- The worker generates real vanilla chunks with the test seed, returns compact column data.
- Client A uploads the result through Minecraft networking; coordinator caches and forwards it.
- Client B imports preliminary columns into DH.

This intentionally uses **four JVMs**: server, two clients, one isolated generation worker. It is not yet a general modpack-compatible worker launcher.

Security scope: local loopback, trusted clients, disposable test worlds. No public deployment. Profile hashing identifies this experiment only, not arbitrary modpack compatibility or client integrity.

## Integration findings

- Public `overwriteChunkDataAsync` accepts native Minecraft chunk objects, not arbitrary `DhApiChunk`.
- DH internal `FullDataSourceV2.setApiDataPointColumn` and `IDhLevel.updateDataSourcesAsync` offer a potential compact-data import path.
- Same-detail merge compares world-generation steps per column. Preliminary data must use a lower step than real-world light-complete data. This is an experimental adapter, not a proven general provenance system.
- Parent aggregation, invalidation, server restarts and modded-world behavior remain unverified. The local same-detail real-chunk precedence test and preliminary-data client restart test passed; see `TEST_RESULTS.md`.

## Verified local run

The four-JVM lab completed a batch of 16 chunks: 16 coordinator acceptances, 16 imports on each client, 32 ACKs. A live gold-platform edit replaced preliminary SURFACE columns with real LIGHT columns; replaying the old preliminary payload did not remove the sampled gold block or downgrade any of the 256 columns. Screenshots were opened and inspected. All four test processes were shut down gracefully.

See `TEST_RESULTS.md` for exact historical evidence, resource snapshots, startup fixes and important limits. That batch used development class directories. The subsequent packaged-JAR production-server tests are recorded separately in `PACKAGED_TEST_RU.md`.

## Development launch

`prepare.ps1` builds the project, exports resolved runtime manifests with `writeLaunchManifests`, then invokes `tools/prepare_lab.py` with Python `-I` to prepare directories and role markers. It stops on build failure and does not pass the EULA-acceptance flag. On this machine, Windows blocked direct `.ps1` execution by policy; the wrapper was syntax-checked only and the policy was not changed. The Gradle/Python preparation steps are independently usable; do not disable security policy just to run this wrapper.

`writeLaunchManifests` exports ModDev's resolved runtime classpath. After building and preparing the lab, `python -I tools/run_process.py coordinator` (or `worker`, `clientA`, `clientB`) launches each role directly without holding a Gradle project lock. Run paths relative to this project folder. EULA is not accepted by the launcher.

The existing `lab/` is retained as test evidence and contains a completed batch, generated worlds, a real control edit and an existing cache. **It is not a fresh or automatically reusable test fixture.** Preserve it; do not expect the single-batch coordinator to resume or repeat the same tasks on restart. The priority-test driver is likewise a one-shot harness tied to the recorded viewer restarts, not a general test runner.

## Not implemented as production features

Canaries, quorum, comprehensive manifests, dynamic worker scheduling, epochs/migrations, durable real-world provenance, portable worker packaging and resource adaptation remain out of scope for the first spike.

Never use the worker's world directory as the coordinator world. Do not copy real saves into the lab.
