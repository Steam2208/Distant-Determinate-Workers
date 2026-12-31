# Local verification checklist

This is a checklist, not evidence that these tests have passed. The completed 0.1.0 four-JVM run on 2026-12-31 is recorded in `TEST_RESULTS.md`: startup, 16-result fan-out, visible screenshots, client preliminary-data restart, a live same-detail precedence/replay check, and graceful shutdown passed. The 0.1.1 activation tests and development dedicated-server smoke evidence are recorded in `ITERATION_01_RU.md`. Subsequent **production-server packaged-JAR** tests passed inactive/coordinator/worker modes and one real worker generation task; see `PACKAGED_TEST_RU.md`. Graphical-client JAR installation and the complete packaged client/server flow remain unverified. Full coordinator restart precedence and comprehensive performance profiling remain unverified. The retained lab is not a fresh reusable fixture.

1. Build with `build.ps1`; require activationTest, protocolTest and dhMergeTest to pass.
2. User must explicitly accept Minecraft EULA; set eula=true only in lab/coordinator and lab/worker.
3. Prepare four run configurations (prepareCoordinatorRun, prepareWorkerRun, prepareClientARun, prepareClientBRun) and role markers via prepare.ps1. Version 0.1.1 requires explicit lab properties plus matching markers; both are supplied by the development setup. Never point these runs at real saves.
4. Run Coordinator and wait for Minecraft's `Done` line. Check loopback binding and test seed.
5. Run Worker and wait for `DLOD_WORKER_WAITING`.
6. Run ClientA and ClientB. Verify each enters the world, not just the title screen.
7. Require DLOD_HANDSHAKE, DLOD_TASK, DLOD_WORKER_DONE, DLOD_ACCEPTED and DLOD_IMPORTED from both clients.
8. Check the coordinator's region data: target chunks 40..43,0..3 must not have been generated there merely to verify results. Region headers must be checked per chunk; a region file's existence alone is insufficient.
9. Inspect ClientB rendering near the generated patch. Imported database data alone does not prove visible rendering.
10. Move a player into a target chunk; modify blocks; verify real update and repeat stale preliminary import. Check data and actual image.
11. Restart clients/coordinator and repeat precedence check. Current prototype does not yet support persistent task/cache recovery.
12. Record process memory/CPU, disk size deltas, frame times, packet bytes and worker generation times separately.
13. Shut down only processes launched for this experiment; keep original instance untouched.

Known boundaries:
- Only default vanilla Overworld, fixed seed, fixed minimal build; manifest is a static lab identifier, not an automatically verified modpack manifest.
- One predetermined 4x4 chunk batch; no general region-demand scheduling.
- Trusted loopback clients only; no reputation/canary/quorum system.
- Worker mailbox contains only UUID-named requests under lab/mailbox.
- Worker is manually launched, not installed as an automatic client subprocess.
- Current disk commits and column encoding/import run on game threads in bounded small batches; this must move to budgeted staging before production.
- Imported SURFACE-stage data intentionally prioritizes actual LIGHT-stage DH updates. This repurposes a DH generation-stage field, not a universal provenance API; parent propagation and regeneration interaction need full integration testing.
