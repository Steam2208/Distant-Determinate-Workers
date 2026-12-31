# Development setup

## Scope

Experimental Minecraft 1.21.1 / NeoForge 21.1.264 / Distant Horizons 3.5.0 add-on.
The source snapshot is 0.2.0. It is not ready for public servers or real saves.
See [the Russian iteration report](ITERATION_02_RU.md) for implementation status.

## Build a fresh checkout

Requirements: JDK 21 and Gradle 8.14.3 on PATH. No Gradle wrapper or third-party
JARs are committed. Obtain Distant Horizons separately from its official distribution.
The existing build expects this layout:

```text
workspace/
  mods/
    DistantHorizons-3.5.0-1.21.1-fabric-neoforge.jar
  Distant-Determinate-Workers/
    build.gradle
    src/
```

Run in the repository directory:

```powershell
gradle build
```

The first build needs network access for NeoForge and Gradle dependencies.
Later builds may use `--offline` once all dependencies are cached.
JAR output: `build/libs/distributed-lod-prototype-0.2.0.jar`.
The `check` task runs the assertion-based protocol, activation, cache, dynamic-core,
DH merge and DH conversion tests. These do not prove in-game rendering correctness.

`build.ps1` is a historical local shortcut using a sibling `virtual-ores` Gradle
installation and cache. It is not a self-contained bootstrap for a fresh checkout.
Use the installed Gradle command above instead; do not disable system security policies.

## Lab execution

The mod is inactive by default. Explicit lab activation requires role properties,
matching marker files and (for a contributor/worker) a validated sibling mailbox.
Starting a dedicated Minecraft server also requires the operator's EULA acceptance;
this repository does not distribute accepted EULA files.

Existing launch tools are experimental and contain version-specific assumptions.
`tools/run_interactive.py` defaults to **0.1.2** for historical compatibility;
pass `--version 0.2.0` explicitly to select the dynamic packaged JAR. Dynamic readiness
requires at least 24 accepted results, 16 imports per client, 32 ACKs and packaged
class origins in all four JVMs, rather than the old fixed batch-complete marker.
The dynamic interactive preset uses radius 12, a 512-entry / 16 MiB preliminary
cache and a 512-target-chunk worker session budget (not a total world disk quota).
It places the two lab players in spectator mode for flight. The optional
`tools/verify_dynamic_lab.py --run <run-directory>` then moves only the lab viewer
and checks four fresh accepted/imported chunks around their new position.
See [the dynamic interactive report](DYNAMIC_LAB_RU.md) for the actual run outcome.
Never reuse occupied world/cache/mailbox directories.

Keep all servers loopback-only. Use disposable, separate coordinator and worker worlds.
Never put this experimental JAR into a working modpack or share real world saves.

## Repository contents

Committed: source, tests, build definitions, launcher/test scripts and reports.
Excluded: `lab/`, worlds, logs, screenshots, downloaded runtimes, dependencies,
Gradle caches, local assistant settings and build products.

Historical reports reference ignored local evidence files. Those paths are not
promises that the corresponding logs, screenshots or JARs are available on GitHub.
Third-party Minecraft, NeoForge and DH components retain their own licenses;
the repository's MIT license applies to this project's code, not to those components.
