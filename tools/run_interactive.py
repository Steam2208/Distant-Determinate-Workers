"""Launch a persistent, isolated production-JAR interactive lab.
Only existing authorized server EULAs are reused. Stop via run/stop.request.
Server commands: create run/commands/{coordinator|worker}-<unique>.txt.
"""
from pathlib import Path
import argparse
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


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--server-runtime', type=Path, required=True)
    parser.add_argument('--client-runtime', type=Path, required=True)
    parser.add_argument('--run', type=Path, required=True)
    parser.add_argument('--version', choices=('0.1.2', '0.2.0'), default='0.1.2')
    parser.add_argument('--radius', type=int, default=None)
    parser.add_argument('--viewers', type=int, default=1)
    args = parser.parse_args()
    dynamic = args.version == '0.2.0'
    if args.radius is None:
        args.radius = 512 if dynamic else 20
    if args.radius < 1 or args.radius > 512:
        raise ValueError('--radius must be 1..512')
    if args.viewers < 1 or args.viewers > 4:
        raise ValueError('--viewers must be 1..4')
    viewer_roles = ['viewer' if i == 1 else f'viewer{i}' for i in range(1, args.viewers + 1)]
    client_roles = ['contributor'] + viewer_roles
    def client_username(role):
        if role == 'contributor':
            return 'LodWorker'
        return 'LodViewer' if role == 'viewer' else 'LodViewer' + role.removeprefix('viewer')
    server_runtime = args.server_runtime.resolve(strict=True)
    client_runtime = args.client_runtime.resolve(strict=True)
    run = args.run.resolve()
    if run.parent != LAB.resolve() or not run.name.startswith('interactive-'):
        raise RuntimeError('Run must be a new interactive-* lab child')
    for runtime in (server_runtime, client_runtime):
        if not runtime.is_relative_to((LAB / 'packaged-runtimes').resolve()):
            raise RuntimeError('Dedicated installed runtime required')
    for port in (25575, 25576):
        with socket.socket() as probe:
            probe.bind(('127.0.0.1', port))
    servers = {role: LAB / role for role in ('coordinator', 'worker')}
    for role, directory in servers.items():
        if 'eula=true' not in (directory / 'eula.txt').read_text().splitlines():
            raise RuntimeError('Existing authorized server EULA required')
        if 'server-ip=127.0.0.1' not in (directory / 'server.properties').read_text().splitlines():
            raise RuntimeError('Loopback binding required')
        if (directory / 'dlod-lab.marker').read_text().strip() != 'distributed-lod-lab-v1:' + role:
            raise RuntimeError('Correct role marker required')
        if any((directory / 'mods').iterdir()):
            raise RuntimeError('Refusing nonempty server mods folder')
    mailbox = LAB / 'mailbox'
    if any(mailbox.iterdir()):
        raise RuntimeError('Refusing nonempty shared mailbox')
    suffix = run.name.removeprefix('interactive-')
    cache_name = 'dlod-cache-interactive-' + suffix
    if (servers['coordinator'] / cache_name).exists():
        raise RuntimeError('Refusing existing cache')
    directories = dict(servers)
    directories.update({role: LAB / ('interactive-' + role + '-' + suffix) for role in client_roles})
    addon = ROOT / ('build/libs/distributed-lod-prototype-' + args.version + '.jar')
    dh = ROOT.parent / 'mods/DistantHorizons-3.5.0-1.21.1-fabric-neoforge.jar'
    sources = [(p, sha256(p)) for p in (addon, dh)]
    run.mkdir()
    (run / 'commands').mkdir()
    (run / 'consumed-commands').mkdir()
    (run / 'preserved-server-mods').mkdir()
    for role in client_roles:
        directory = directories[role]
        directory.mkdir()
        (directory / 'mods').mkdir()
        write_new(directory / 'dlod-lab.marker', 'distributed-lod-lab-v1:client\n')
        write_new(directory / 'options.txt', 'version:3955\nrenderDistance:6\nsimulationDistance:5\nmaxFps:30\nenableVsync:false\nsoundCategory_master:0.0\npauseOnLostFocus:false\nonboardAccessibility:false\ncloudStatus:0\ngraphicsMode:0\nfov:0.0\n')
    spec = importlib.util.spec_from_file_location('client_dependencies', ROOT / 'tools/prepare_client_dependencies.py')
    helper = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(helper)
    entries = helper.libraries(client_runtime)
    classpath = []
    for entry in entries:
        artifact = entry['downloads']['artifact']
        path = (client_runtime / 'libraries' / artifact['path']).resolve(strict=True)
        expected = artifact.get('sha1')
        if expected and hashlib.sha1(path.read_bytes()).hexdigest() != expected:
            raise RuntimeError('Client library hash mismatch')
        classpath.append(path.as_posix())
    classpath.append((client_runtime / 'versions/1.21.1/1.21.1.jar').as_posix())
    neo = json.loads((client_runtime / 'versions/neoforge-21.1.264/neoforge-21.1.264.json').read_text())
    assets = ROOT.parent / 'virtual-ores/.gradle-user-home/caches/neoformruntime/assets'
    variables = {'library_directory': (client_runtime / 'libraries').as_posix(), 'classpath_separator': ';', 'version_name': 'neoforge-21.1.264'}
    def substitute(value):
        for key, replacement in variables.items():
            value = value.replace('${' + key + '}', replacement)
        if '${' in value:
            raise RuntimeError('Unexpanded launch variable')
        return value
    quote = lambda value: '"' + value.replace('\\', '\\\\').replace('"', '\\"') + '"'
    installed = []
    processes, readers, lines = {}, [], {}
    env = dict(os.environ)
    for key in ('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS', 'MOD_CLASSES', 'CLASSPATH'):
        env.pop(key, None)
    state = {'wrapper_pid': os.getpid(), 'run': str(run), 'version': args.version,
             'scheduler': 'dynamic' if dynamic else 'fixed', 'runtime': 'production',
             'server_runtime': str(server_runtime), 'client_runtime': str(client_runtime),
             'addon_sha256': sources[0][1], 'cache': str(servers['coordinator'] / cache_name),
             'directories': {k: str(v) for k, v in directories.items()}, 'processes': {}}
    def launch(role):
        directory = directories[role]
        cpus = os.cpu_count() or 4
        large = dynamic and args.radius >= 128
        if role == 'worker':
            proc_cap = str(min(12, max(4, cpus - 4)))
            heap = '-Xmx4G' if large else '-Xmx3G'
        elif role == 'coordinator':
            proc_cap = str(min(4, cpus))
            heap = '-Xmx4G' if large else '-Xmx2G'
        else:
            proc_cap = str(min(6, cpus))
            heap = '-Xmx3G' if large else '-Xmx2G'
        vm = ['-Xms512M', heap, '-XX:ActiveProcessorCount=' + proc_cap, '-Ddlod.lab=true',
              '-Ddlod.role=' + (role if role in servers else 'client'),
              '-Xlog:class+load=info:file=interactive-classes-' + suffix + '.log']
        if role in ('worker', 'contributor'):
            vm.append('-Ddlod.mailbox=' + str(mailbox))
        if role == 'contributor':
            vm.append('-Ddlod.worker=true')
        if role == 'coordinator':
            vm.append('-Ddlod.cacheName=' + cache_name)
            if dynamic:
                cache_entries = '524288' if large else '8192'
                cache_bytes = '8589934592' if large else '134217728'
                mem_bytes = '2147483648' if large else '134217728'
                vm += ['-Ddlod.scheduler=dynamic', '-Ddlod.radiusChunks=' + str(args.radius),
                       '-Ddlod.maxCachedChunks=' + cache_entries, '-Ddlod.maxCacheBytes=' + cache_bytes,
                       '-Ddlod.memoryCacheBytes=' + mem_bytes]
        if dynamic and role == 'worker':
            vm.append('-Ddlod.worker.maxChunks=' + ('65536' if large else '8192'))
        if role in servers:
            original = server_runtime / 'libraries/net/neoforged/neoforge/21.1.264/win_args.txt'
            tokens = shlex.split(original.read_text(), comments=True)
            libraries = (server_runtime / 'libraries').as_posix()
            tokens = [value.replace('libraries/', libraries + '/') for value in tokens]
            tokens = [('-DlibraryDirectory=' + libraries) if value == '-DlibraryDirectory=libraries' else value for value in tokens]
            tokens += ['--nogui', '--world', 'interactive-world-' + suffix]
        else:
            natives = directory / 'natives'
            natives.mkdir()
            tokens = ['-Djava.library.path=' + natives.as_posix(), '-Djna.tmpdir=' + natives.as_posix(),
                      '-Dorg.lwjgl.system.SharedLibraryExtractPath=' + natives.as_posix(), '-Dio.netty.native.workdir=' + natives.as_posix()]
            tokens += [substitute(value).replace('-DignoreList=client-extra,neoforge-21.1.264.jar',
                       '-DignoreList=client-extra,neoforge-21.1.264.jar,1.21.1.jar')
                       for value in neo['arguments']['jvm']]
            name = client_username(role)
            offline_id = bytearray(hashlib.md5(('OfflinePlayer:' + name).encode()).digest())
            offline_id[6] = (offline_id[6] & 15) | 48
            offline_id[8] = (offline_id[8] & 63) | 128
            tokens += ['-cp', ';'.join(classpath), neo['mainClass']]
            tokens += neo['arguments']['game']
            tokens += ['--username', name, '--uuid', str(uuid.UUID(bytes=bytes(offline_id))), '--accessToken', '0',
                       '--userType', 'legacy', '--version', 'neoforge-21.1.264', '--versionType', 'release',
                       '--gameDir', str(directory), '--assetsDir', str(assets), '--assetIndex', '17',
                       '--width', '960', '--height', '600', '--quickPlayMultiplayer', '127.0.0.1:25575']
        argfile = run / (role + '.args')
        write_new(argfile, '\n'.join(quote(value) for value in vm + tokens) + '\n')
        command = [shutil.which('java'), '@' + str(argfile)]
        child = subprocess.Popen(command, cwd=directory, env=env, stdin=subprocess.PIPE,
                                 stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                 encoding='utf-8', errors='replace', text=True, bufsize=1)
        processes[role] = child
        lines[role] = []
        state['processes'][role] = {'pid': child.pid, 'command': command}
        (run / 'state.json').write_text(json.dumps(state, indent=2), encoding='utf-8')
        print('INTERACTIVE_PROCESS ' + role + ' pid=' + str(child.pid), flush=True)
        def drain():
            with (run / (role + '.log')).open('x', encoding='utf-8') as log:
                for line in child.stdout:
                    lines[role].append(line)
                    log.write(line)
                    log.flush()
                    if any(word in line for word in ('DLOD_', 'Done (', 'FATAL', 'Exception in thread', 'logged in')):
                        print(role + ': ' + line.rstrip(), flush=True)
        thread = threading.Thread(target=drain, daemon=True)
        thread.start()
        readers.append(thread)
    def check_alive():
        for role, child in processes.items():
            if child.poll() is not None:
                raise RuntimeError(role + ' exited: ' + str(child.returncode))
    def commands():
        for path in sorted((run / 'commands').glob('*.txt')):
            role = path.name.split('-', 1)[0]
            if role not in servers or role not in processes:
                continue
            text = path.read_text(encoding='utf-8')
            path.rename(run / 'consumed-commands' / path.name)
            processes[role].stdin.write(text.rstrip() + '\n')
            processes[role].stdin.flush()
    def wait_for(role, marker, timeout=240):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            check_alive()
            if (run / 'stop.request').exists():
                raise RuntimeError('Stop requested during startup')
            commands()
            if any(marker in line for line in lines[role]):
                return
            time.sleep(.25)
        raise TimeoutError(role + ' did not become ready: ' + marker)
    try:
        for role, directory in directories.items():
            for source, expected in sources:
                target = directory / 'mods' / source.name
                with source.open('rb') as src, target.open('xb') as dst:
                    shutil.copyfileobj(src, dst)
                if role in servers:
                    installed.append((role, target, expected))
                if sha256(target) != expected:
                    raise RuntimeError('Copied JAR hash mismatch')
        launch('coordinator')
        wait_for('coordinator', 'DLOD_STARTED role=coordinator')
        launch('worker')
        wait_for('worker', 'DLOD_WORKER_WAITING')
        launch('contributor')
        wait_for('contributor', 'DLOD_HANDSHAKE role=worker')
        for vr in viewer_roles:
            launch(vr)
            wait_for(vr, 'DLOD_HANDSHAKE role=viewer')
        if dynamic:
            # Spectator enables flight for the manual test without changing mod behavior.
            cmds = ['gamemode spectator LodWorker', 'tp LodWorker 0.5 140 40.5 -90 15']
            for idx, vr in enumerate(viewer_roles):
                uname = client_username(vr)
                offset_x = 0.5 if idx == 0 else -24.5 * idx
                offset_z = 24.5 if idx == 0 else -24.5 * idx
                cmds.append('gamemode spectator ' + uname)
                cmds.append(f'tp {uname} {offset_x} 140 {offset_z} -90 15')
            processes['coordinator'].stdin.write('\n'.join(cmds) + '\n')
            processes['coordinator'].stdin.flush()
        else:
            wait_for('coordinator', 'DLOD_BATCH_COMPLETE accepted=16', timeout=300)
        end = time.monotonic() + (600 if dynamic else 120)
        minimum = 16
        required_accepted = 24 if dynamic else 16
        while time.monotonic() < end:
            check_alive()
            commands()
            counts = {role: sum('DLOD_IMPORTED ' in line for line in lines[role]) for role in client_roles}
            acks = sum('DLOD_CLIENT_ACK ' in line for line in lines['coordinator'])
            accepted = sum('DLOD_ACCEPTED ' in line for line in lines['coordinator'])
            if accepted >= required_accepted and min(counts.values()) >= minimum and acks >= len(client_roles) * minimum:
                break
            time.sleep(.25)
        else:
            raise TimeoutError('Missing completed imports or acknowledgments')
        for role, directory in directories.items():
            classes = (directory / ('interactive-classes-' + suffix + '.log')).read_text(errors='replace')
            if not any('local.distributedlod.DistributedLod source:' in line and addon.name in line for line in classes.splitlines()):
                raise RuntimeError('Packaged class origin not confirmed for ' + role)
        write_new(run / 'ready.json', json.dumps({'accepted': accepted, 'client_imports': counts, 'acks': acks,
            'packaged_jar_origin_all_four': True, 'state': state}, indent=2))
        print('INTERACTIVE_READY accepted=' + str(accepted) + ' imports=' + str(counts) +
              ' acks=' + str(acks) + '; processes remain running', flush=True)
        while not (run / 'stop.request').exists():
            # Closing a GUI is allowed during manual play; the other processes remain available.
            commands()
            time.sleep(.5)
    except BaseException as exc:
        write_new(run / 'failed.json', json.dumps({'error': repr(exc), 'state': state}, indent=2))
        print('INTERACTIVE_FAILED ' + repr(exc), flush=True)
        raise
    finally:
        for role in reversed(client_roles):
            child = processes.get(role)
            if child is not None and child.poll() is None:
                control = directories[role] / 'dlod-control.txt'
                if not control.exists():
                    write_new(control, 'stop')
        for role in ('coordinator', 'worker'):
            child = processes.get(role)
            if child is not None and child.poll() is None:
                try:
                    child.stdin.write('stop\n')
                    child.stdin.flush()
                except OSError:
                    pass
        for role, child in processes.items():
            if child.poll() is None:
                try:
                    child.wait(timeout=60)
                except subprocess.TimeoutExpired:
                    child.terminate()
                    child.wait(timeout=20)
        for thread in readers:
            thread.join(timeout=5)
        for role, target, expected in installed:
            if target.is_file() and sha256(target) == expected:
                preserved = run / 'preserved-server-mods' / role
                preserved.mkdir(exist_ok=True)
                target.rename(preserved / target.name)
        write_new(run / 'stopped.json', json.dumps({role: child.returncode for role, child in processes.items()}, indent=2))
        print('INTERACTIVE_STOPPED owned processes only', flush=True)


if __name__ == '__main__':
    main()
