"""Verify production mode without -Ddlod.lab, external worker processes, or shared mailbox."""
from pathlib import Path
import hashlib
import importlib.util
import json
import os
import shlex
import shutil
import socket
import subprocess
import threading
import time
import uuid

ROOT = Path(__file__).resolve().parent.parent
LAB = ROOT / 'lab'


def write_new(path, text):
    with path.open('x', encoding='utf-8') as stream:
        stream.write(text)


def main():
    server_runtime = (LAB / 'packaged-runtimes/neoforge-21.1.264-d016ca0f57').resolve(strict=True)
    client_runtime = (LAB / 'packaged-runtimes/client-21.1.264-e7de5cb64d').resolve(strict=True)
    with socket.socket() as probe:
        probe.bind(('127.0.0.1', 25577))

    stamp = time.strftime('%Y%m%d-%H%M%S')
    run = (LAB / f'prod-smoke-{stamp}').resolve()
    srv_dir = run / 'server'
    cli_dir = run / 'client'
    for d in (run, srv_dir, srv_dir / 'mods', srv_dir / 'config', cli_dir, cli_dir / 'mods', cli_dir / 'natives'):
        d.mkdir(parents=True, exist_ok=True)

    # Reuse authorized EULA cleanly
    eula = LAB / 'coordinator/eula.txt'
    if 'eula=true' not in eula.read_text().splitlines():
        raise RuntimeError('Existing authorized EULA required')
    shutil.copy2(eula, srv_dir / 'eula.txt')
    write_new(srv_dir / 'server.properties',
              'server-ip=127.0.0.1\nserver-port=25577\nonline-mode=false\nlevel-seed=9876543210123\n'
              'view-distance=6\nsimulation-distance=5\nmax-players=4\nmotd=DLOD Production Smoke\n')

    addon = ROOT / 'build/libs/distributed-lod-prototype-0.2.0.jar'
    dh = ROOT.parent / 'mods/DistantHorizons-3.5.0-1.21.1-fabric-neoforge.jar'
    for target_mods in (srv_dir / 'mods', cli_dir / 'mods'):
        for src in (addon, dh):
            shutil.copy2(src, target_mods / src.name)

    write_new(cli_dir / 'options.txt',
              'version:3955\nrenderDistance:6\nsimulationDistance:5\nmaxFps:30\nenableVsync:false\n'
              'soundCategory_master:0.0\npauseOnLostFocus:false\nonboardAccessibility:false\ncloudStatus:0\n')

    spec = importlib.util.spec_from_file_location('client_dependencies', ROOT / 'tools/prepare_client_dependencies.py')
    helper = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(helper)
    classpath = [(client_runtime / 'libraries' / entry['downloads']['artifact']['path']).resolve(strict=True).as_posix()
                 for entry in helper.libraries(client_runtime)]
    classpath.append((client_runtime / 'versions/1.21.1/1.21.1.jar').as_posix())
    neo = json.loads((client_runtime / 'versions/neoforge-21.1.264/neoforge-21.1.264.json').read_text())
    assets = ROOT.parent / 'virtual-ores/.gradle-user-home/caches/neoformruntime/assets'
    variables = {'library_directory': (client_runtime / 'libraries').as_posix(), 'classpath_separator': ';', 'version_name': 'neoforge-21.1.264'}
    sub = lambda v: v.replace('${library_directory}', variables['library_directory']).replace('${classpath_separator}', ';').replace('${version_name}', 'neoforge-21.1.264')
    quote = lambda v: '"' + v.replace('\\', '\\\\').replace('"', '\\"') + '"'

    srv_tokens = shlex.split((server_runtime / 'libraries/net/neoforged/neoforge/21.1.264/win_args.txt').read_text(), comments=True)
    libs = (server_runtime / 'libraries').as_posix()
    srv_tokens = [t.replace('libraries/', libs + '/') for t in srv_tokens]
    srv_tokens = [('-DlibraryDirectory=' + libs) if t == '-DlibraryDirectory=libraries' else t for t in srv_tokens]
    srv_tokens = ['-Xms512M', '-Xmx3G', '-XX:ActiveProcessorCount=4'] + srv_tokens + ['--nogui']

    uname = 'ProdTester'
    oid = bytearray(hashlib.md5(('OfflinePlayer:' + uname).encode()).digest())
    oid[6] = (oid[6] & 15) | 48
    oid[8] = (oid[8] & 63) | 128
    nat = cli_dir / 'natives'
    cli_tokens = ['-Xms512M', '-Xmx3G', '-XX:ActiveProcessorCount=6',
                  '-Djava.library.path=' + nat.as_posix(), '-Djna.tmpdir=' + nat.as_posix(),
                  '-Dorg.lwjgl.system.SharedLibraryExtractPath=' + nat.as_posix(),
                  '-Dio.netty.native.workdir=' + nat.as_posix()]
    cli_tokens += [sub(v).replace('-DignoreList=client-extra,neoforge-21.1.264.jar',
                   '-DignoreList=client-extra,neoforge-21.1.264.jar,1.21.1.jar') for v in neo['arguments']['jvm']]
    cli_tokens += ['-cp', ';'.join(classpath), neo['mainClass']]
    cli_tokens += neo['arguments']['game']
    cli_tokens += ['--username', uname, '--uuid', str(uuid.UUID(bytes=bytes(oid))), '--accessToken', '0',
                   '--userType', 'legacy', '--version', 'neoforge-21.1.264', '--versionType', 'release',
                   '--gameDir', str(cli_dir), '--assetsDir', str(assets), '--assetIndex', '17',
                   '--width', '960', '--height', '600', '--quickPlayMultiplayer', '127.0.0.1:25577']

    write_new(run / 'server.args', '\n'.join(quote(t) for t in srv_tokens) + '\n')
    write_new(run / 'client.args', '\n'.join(quote(t) for t in cli_tokens) + '\n')

    env = dict(os.environ)
    for k in ('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS', 'MOD_CLASSES', 'CLASSPATH'):
        env.pop(k, None)

    logs = {'server': [], 'client': []}
    procs = {}

    def spawn(role, cwd, args_file):
        p = subprocess.Popen([shutil.which('java'), '@' + str(args_file)], cwd=cwd, env=env,
                             stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             encoding='utf-8', errors='replace', text=True, bufsize=1)
        procs[role] = p
        def drain():
            with (run / f'{role}.log').open('x', encoding='utf-8') as f:
                for line in p.stdout:
                    logs[role].append(line)
                    f.write(line)
                    f.flush()
                    if any(w in line for w in ('DLOD_', 'Done (', 'FATAL', 'Exception in thread', 'logged in')):
                        print(f'{role}: {line.rstrip()}', flush=True)
        threading.Thread(target=drain, daemon=True).start()

    try:
        spawn('server', srv_dir, run / 'server.args')
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            if procs['server'].poll() is not None:
                raise RuntimeError('Server exited early: ' + str(procs['server'].returncode))
            if any('DLOD_STARTED role=coordinator mode=production' in l for l in logs['server']):
                break
            time.sleep(0.25)
        else:
            raise TimeoutError('Server did not start in production mode')

        spawn('client', cli_dir, run / 'client.args')
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            for r, p in procs.items():
                if p.poll() is not None:
                    raise RuntimeError(f'{r} exited early: {p.returncode}')
            local_ready = any('DLOD_LOCAL_GENERATOR_READY' in l for l in logs['client'])
            accepted = sum('DLOD_ACCEPTED ' in l for l in logs['server'])
            imported = sum('DLOD_IMPORTED ' in l for l in logs['client'])
            acks = sum('DLOD_CLIENT_ACK ' in l for l in logs['server'])
            if local_ready and accepted >= 8 and imported >= 8 and acks >= 8:
                result = {
                    'mode': 'production-no-lab-flags',
                    'seed': 9876543210123,
                    'local_generator_ready': True,
                    'accepted': accepted,
                    'imported': imported,
                    'acks': acks,
                    'run': str(run),
                }
                write_new(run / 'production-verified.json', json.dumps(result, indent=2))
                print('PRODUCTION_SMOKE_PASS ' + json.dumps(result, indent=2), flush=True)
                return
            time.sleep(0.5)
        raise TimeoutError('Production smoke timed out before reaching 8 accepted/imported/acked sections')
    finally:
        if 'server' in procs and procs['server'].poll() is None:
            try:
                procs['server'].stdin.write('stop\n')
                procs['server'].stdin.flush()
            except OSError:
                pass
        for p in procs.values():
            try:
                p.wait(timeout=20)
            except subprocess.TimeoutExpired:
                p.terminate()
                try:
                    p.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    p.kill()


if __name__ == '__main__':
    main()

