<p align="center">
  <img src="src/main/resources/assets/distributedlod/icon.svg" width="96" height="96" alt="Distant Determinate Workers Icon"/>
</p>

<h1 align="center">Distant Determinate Workers (<code>distributedlod</code>)</h1>

<p align="center">
  Distributed, deterministic client-side LOD generation and shared SQLite cache coordination for <strong>Distant Horizons 3.5.0</strong> on <strong>Minecraft 1.21.1 / NeoForge 21.1.264+</strong>.
</p>

---

## Overview

In standard multiplayer setups, Distant Horizons (DH) either forces the server to generate terrain for distant LODs or requires every player to explore areas on their own.

**Distant Determinate Workers** turns the dedicated server into a **lightweight conductor and shared LOD database**, while **connected clients deterministically compute LOD sections on their own CPUs** and share the results with everyone else in the same dimension:

- **Zero server chunk generation for LODs:** On startup, the dedicated server forces DH to `generatorPlan = DISABLED` and `savedLodsOnly = true` and never generates world chunks to feed LODs.
- **Deterministic client workers:** Clients receive a dimension's world-generation bundle and profile hash (`HELLO`), compute `4096`-column DH sections locally in an isolated generator context, and upload compressed payloads to the server.
- **Shared bounded SQLite cache:** The server stores validated sections per dimension in a single WAL-mode SQLite file (`world/dlod-cache/sections-<profile>.sqlite`) and streams missing/upgraded sections (`IMPORT`) to nearby players.
- **Multi-dimension isolation:** Overworld, Nether, End, and custom/modded dimensions each maintain an independent coordinator state, planner, and SQLite database, switching cleanly across portals and respawns.
- **Live block-edit sync:** Block breaks, placements, and explosions mark `detail=6` sections dirty and rebake them in the background from loaded server chunks without wiping surrounding cached LODs.

---

## Requirements

- **Minecraft:** `1.21.1`
- **Mod Loader:** NeoForge `21.1.264+`
- **Required Dependency (server & clients):** Distant Horizons `3.5.0`
- **Optional Terrain Compatibility:** Includes an optional Mixin (`OrigeonLandmarkMixin`) and Nether bridge for Origeon (`1.6.0+1.21.1`).

> **Trust Model:** Designed for trusted multiplayer servers and friend groups. Uploaded section payloads are verified for SHA-256 integrity, profile/dimension match, coordinates, height bounds, and compression limits, rather than re-simulating terrain on the server.

---

## How It Works

1. **Coarse-to-Fine Horizon Planning (`SectionPlanner`):**
   - Builds `STEP_SURFACE` (`S`) rings outward from each player across DH detail levels:
     - `detail=6` (`4x4` chunks) up to `24` chunks
     - `detail=7` (`8x8` chunks) up to `64` chunks
     - `detail=8` (`16x16` chunks) up to `128` chunks
     - `detail=9` (`32x32` chunks) up to `256` chunks
     - `detail=10` (`64x64` chunks) up to `radiusChunks` (default `512`)
   - Prioritizes near-player sections and coarse horizon details (`detail 7..10`) first on delivery so the distant horizon fills quickly, then upgrades `detail=6` sections to `STEP_FEATURES` (`C`) within `featuresRadiusChunks`.
2. **Spyglass Refinement (`ZOOM`):**
   - When zooming in with a spyglass (`CameraZoom`), the client notifies the server of the target chunk coordinates so `detail 9 -> 7` `STEP_SURFACE` sections along that line of sight are prioritized.
3. **Viewer / Worker Opt-Out (No Extra UI):**
   - Controlled directly through Distant Horizons' **Distant Generator Plan** option in-game:
     - `DISABLED` &rarr; **`viewer`** (receives LODs from the server, contributes nothing)
     - `SURFACE_ONLY` &rarr; **`worker:surface`** (generates `STEP_SURFACE` tasks only)
     - `CHUNKS_ONLY` &rarr; **`worker:chunks`** (generates `STEP_FEATURES` tasks only)
     - `SURFACE_THEN_CHUNKS` &rarr; **`worker:both`** (contributes both stages)
   - Clients can also disable contribution persistently via `allowContribution = false` in `config/dlod-client.toml`.

---

## Configuration

### Common / Server (`config/dlod-common.toml`)

| Key | Default | Range | Description |
| --- | --- | --- | --- |
| `coordinator.enabled` | `true` | `true` / `false` | Enables distributed LOD coordination on dedicated servers. |
| `coordinator.radiusChunks` | `512` | `16..512` | Maximum LOD render/scheduling chunk radius synced to clients. |
| `coordinator.featuresRadiusChunks` | `512` | `4..512` | Radius for upgrading `detail=6` sections from `SURFACE` to `FEATURES`. Lowering to `64` or `128` prevents clients from spending long background CPU time on far `detail=6` features after the `512`-chunk horizon is visible. |
| `coordinator.maxCachedSections` | `524288` | `64..1048576` | Maximum cached sections per dimension SQLite DB. |
| `coordinator.maxCacheBytes` | `4294967296` (4 GiB) | `2 MiB..16 GiB` | Maximum disk cache size per dimension DB. |
| `coordinator.maxMemoryBytes` | `268435456` (256 MiB) | `2 MiB..8 GiB` | Maximum in-memory LRU cache per dimension DB. |
| `coordinator.workerWindow` | `8` | `1..48` | Max parallel generation tasks leased to one contributing client. |
| `coordinator.importWindow` | `24` | `1..128` | Max unacknowledged `IMPORT` packets in flight per client. |

### Client (`config/dlod-client.toml`)

| Key | Default | Description |
| --- | --- | --- |
| `worker.allowContribution` | `true` | Allows the client to accept worker tasks when DH's Distant Generator Plan is enabled. |

---

## Performance Notes

- **Running multiple clients on one PC:** If you run two Minecraft clients on the same machine in the same dimension, keep Distant Horizons' `numberOfThreads` around `2–3` (or switch the second client to `Distant Generator Plan = DISABLED`), since both clients otherwise run full DH thread pools plus `dlod-local-worker` threads while importing double the section stream.
- **Reducing sustained background CPU:** After the `512`-chunk surface horizon completes, clients continue processing `detail=6` `STEP_FEATURES` out to `featuresRadiusChunks` (`512` chunks covers up to ~`66,000` sections per dimension). Setting `featuresRadiusChunks = 64` or `128` reduces `FEATURES` work by 15x–60x while keeping distant rings rendered via `detail 7..10`.

---

## Building & Testing

Requirements: **JDK 21** and **Gradle 8.14.3** on `PATH` (no Gradle wrapper is committed).

1. Place `DistantHorizons-3.5.0-1.21.1-fabric-neoforge.jar` in `../mods/` relative to the repository root (or update `dhJar` in [build.gradle](build.gradle)).
2. Build the mod JAR and run all automated verification suites:

```powershell
gradle build check
```

`check` runs the six offline Java test suites (`protocolTest`, `dhMergeTest`, `activationTest`, `labCacheTest`, `dynamicCoreTest`, `dhImportTest`). Built artifacts are written to `build/libs/`.

---

## License

MIT — see [LICENSE](LICENSE).
