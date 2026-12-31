# Verification results — 0.1.0 — 2026-12-31

This is the historical four-JVM 0.1.0 report. The 0.1.1 activation refactor and its separate server smoke results are recorded in [ITERATION_01_RU.md](ITERATION_01_RU.md); do not interpret this batch as having been rerun after that refactor.

## Result

**The local four-JVM experiment ran successfully:** one coordinator, two graphical clients, and one separate headless terrain worker. This is an experimental DH 3.5.0 integration, not a production-ready add-on.

All worlds and runtime changes were confined to `lab/`. The original instance's mod JARs and saves were not deliberately changed. Minecraft EULA was accepted only in the two disposable server directories, following the user's explicit authorization.

## Build and focused tests

Java 21.0.11; ModDev 2.0.78; NeoForge 21.1.264; Minecraft 1.21.1; installed DH 3.5.0.

The latest diagnostic build completed successfully:

```text
DH_MERGE_TEST_PASS checks=5 (actual FullDataSourceV2; mock wrappers; not a rendering/restart test)
PROTOCOL_TEST_PASS checks=9 encodedBytes=175 profile=8592c9200af4a88f9dc8a85933e3e1c64d32593388ece869c515a4c6cef2551e
BUILD SUCCESSFUL in 9s
```

The 175-byte result is synthetic uniform test data, not realistic terrain bandwidth. Protocol tests cover deterministic encoding, round trip and malformed input. DH tests use the actual FullDataSourceV2 implementation with mock wrappers; the parent check proves only that aggregation creates a column.

Artifact: `build/libs/distributed-lod-prototype-0.1.0.jar`. Initial artifact checks found valid mod metadata and no bundled Minecraft/DH classes. Actual gameplay used development class directories, **not a separately installed packaged JAR**; packaged deployment remains untested.

## Real runtime batch

- Coordinator reached `Done` and `DLOD_STARTED` at 12:08:31, worker at 12:08:35.
- Both clients joined, completed the static-profile handshake and advertised worker/viewer roles.
- Fixed target: chunk X=40..43, Z=0..3; overworld; seed 63182641025.
- Coordinator issued 16 tasks; Client A passed each through the mailbox to the fourth JVM.
- Worker generated/scanned/encoded 16 chunks; Client A uploaded all 16.
- Coordinator accepted and cached 16 results, forwarded them to both clients.
- Each client logged **16 successful imports**, and the coordinator received **32 ACKs**.
- First task: 12:09:07; last acceptance: 12:09:46; last client ACKs: 12:09:50. This includes mailbox/tick/network/import scheduling, not just generation.
- Actual compressed payloads: **9,776–13,324 bytes/chunk**, total **182,812 bytes (~178.5 KiB)** for 16 chunks. Packet framing, other Minecraft/DH traffic and the two forwarded copies are additional.

Evidence: `lab/runtime-evidence.json`, all four `lab/<role>/launcher-output.log`, and the 16 `lab/coordinator/dlod-cache/*.bin` files.

### Coordinator non-generation scope

Immediately after the batch, reading the exact 16 target entries in the Anvil region headers found **0/16 persisted on the coordinator**, versus **16/16 on the worker**. Issuance and commit also checked the coordinator's loaded/disk state. This supports isolation for this particular completed batch, not an atomic production guarantee.

Later, moving the viewer closer caused ordinary Minecraft neighbor/protochunk generation to persist target entries on the coordinator. This occurred **after** the batch snapshot. Then the real-change test deliberately loaded the target. Do not interpret the final world directory as still having no target chunks, or region-file existence alone as proof of full-chunk generation.

## Rendering

Screenshots were actually opened and inspected:

- `lab/client-b/screenshots/2026-12-31_12.14.23.png`: distant terrain patch visible from X=480.5, outside the two-chunk vanilla view range. The client's target ChunkHash query still had no real target chunk records at that point. This is visual evidence, not a pixel-level provenance proof; the coordinator had begun normal neighbor generation after the camera move.
- `lab/client-b/screenshots/2026-12-31_12.21.41.png`: daytime distant view including the gold control platform **after stale preliminary replay**.

Earlier screenshots were obstructed by the other player or did not show the target clearly; they were not treated as successful rendering checks.

## Live real-world precedence check

`tools/live_priority_test.py` completed with `DLOD_LIVE_PRIORITY_PASS`. It drove only the disposable coordinator and viewer through local control files.

1. After a viewer process restart, a read from the actual DH provider found chunk 40,0 with **SURFACE=5 on all 256 columns**, gold absent. This verifies persisted preliminary data for this target after client restart, without coordinator result retransmission.
2. The coordinator force-loaded the target and placed a 16×16 gold platform at world Y=180. The viewer was teleported into real chunk range.
3. A DH provider read found **LIGHT=9 on all 256 columns** and a gold block interval [244,245) in sampled relative column (4,4). Coordinates are relative to minY=-64, so this corresponds to world Y=180.
4. The viewer returned to X=480.5. The **original saved 40_0.bin** preliminary payload was replayed through the client's IMPORT handler with a fresh local test token.
5. Import completed; another DH read still found **LIGHT=9 on all 256 columns** and the same gold block interval in sampled column (4,4). The gold control platform was visible on the subsequent screenshot.

Evidence: `lab/live-priority-evidence.json` and viewer log lines tagged `DLOD_LAB_PROBE` / `DLOD_LAB_REPLAY_QUEUED`.

Important limits: stale replay intentionally bypasses server RESULT validation to test DH's same-detail merge directly. It does not prove server-side race handling, every block in the platform, all parent detail levels, or post-change persistence across a coordinator/server restart. A successful IMPORT ACK means the update completed; it does **not** mean lower-priority data replaced existing LIGHT columns.

## Resource observations — not a benchmark

- Worker per-task generation + scanning + encoding: **123–926 ms**, mean **255.3 ms**. Neighbor generation and warm caches affect these timings; this is not a cold independent-chunk benchmark.
- Worker self-reported used Java heap at task completion: up to **598 MiB**; not a heap peak.
- Final post-batch/check snapshot: coordinator working set ~1,307 MiB; worker ~959 MiB; Client A ~1,604 MiB; viewer ~1,245 MiB; approximately **5.0 GiB combined**. Private committed memory was higher. Not peak RSS/working set.
- Whole-GPU snapshot: RTX 2060 SUPER, 28% utilization, 689 MiB used. This includes other applications and is **not attribution to this prototype**.
- Pre-shutdown role folder sizes: coordinator 14,113,371 bytes; worker 8,885,085; Client A 5,008,502; viewer 6,508,520. These include worlds, logs, databases and screenshots and are not disk bandwidth measurements.
- No reliable CPU utilization, per-process GPU load, disk IOPS/write-rate, FPS/frametime or sustained multi-worker benchmark was collected. CPU fields in `lab/resource-snapshot.json` are cumulative seconds, not percentages.

Full snapshot: `lab/resource-snapshot.json`.

## Issues encountered

- Initial real launch exposed duplicate registration of the same payload ID in both directions. Fixed with one playBidirectional registration and DirectionalPayloadHandler; subsequent server/worker/client startups succeeded.
- Initial direct launches lacked the Minecraft runtime classpath and failed. ModDev's RunGameTask populates JavaExec at execution time, so exporting run.classpath returned an empty string. Exporting run.classpathProvider fixed this. Long classpaths are now passed through a Java argfile.
- PowerShell execution-policy bypass was refused in auto mode. No policy was changed; the installed Gradle shell launcher was used directly instead.
- DH emitted a Modrinth update-check timeout and a snow_layer block-state fallback warning; neither prevented the measured batch or live priority test. Exact general block/biome round-trip compatibility remains a production concern.
- The first diagnostic probe had no usable result; explicit async callback error reporting was added and the final live test completed with recorded provider reads.
- Attempts to start the optional event monitor failed tool argument validation; no successful monitor was needed for the results above.

## Shutdown and final evidence checks

All four game processes were stopped through their own lab controls; both servers saved all dimensions. Their harness-tracked launch tasks completed with exit code 0, and an explicit PID check found none of the four game PIDs still running.

Final checks passed: Python helper syntax; JAR ZIP integrity, metadata and absence of bundled Minecraft/DH classes; all 16 unique imported payload digests on each client match the coordinator cache. The viewer has a 17th import entry for the deliberate stale replay, not a 17th generated chunk.

## Remaining limitations

Static lab profile only: no canonical arbitrary-modpack manifest, canaries/quorum, proof of client honesty, durable source provenance, production atomic commit, cache/lease recovery, scheduler adaptation or portable automatic worker packaging. The worker runs synchronously inside its own dedicated JVM; isolation does not eliminate CPU/RAM/disk contention.

SURFACE/LIGHT ranking is an experimental use of DH's generation-stage field. Full parent aggregation, invalidation, server restarts and modded-world behavior remain unverified. Do not install this JAR into the working modpack or expose the offline-mode test server beyond loopback.
