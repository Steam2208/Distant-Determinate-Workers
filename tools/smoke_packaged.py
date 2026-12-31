"""Drive a real production NeoForge server with the addon installed in mods/.
Reuses only an existing authorized lab EULA. Never opens historical worlds.
Only files this invocation created are relocated after its owned JVM exits.
"""
from pathlib import Path
import argparse
import gzip
import hashlib
import io
import json
import os
import re
import shlex
import shutil
import struct
import subprocess
import threading
import time
import uuid
import zipfile

ROOT = Path(__file__).resolve().parent.parent
LAB_CLASSES = ('LabRuntime', 'ClientHooks', 'Worker', 'LabChecks', 'Protocol')


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def validate_result(path, profile):
    compressed = path.read_bytes()
    if not 0 < len(compressed) <= 28000:
        raise AssertionError('Worker compressed size')
    with gzip.GzipFile(fileobj=io.BytesIO(compressed)) as stream:
        raw = stream.read(2_000_001)
    if len(raw) > 2_000_000:
        raise AssertionError('Worker raw size')
    stream = io.BytesIO(raw)
    def read(fmt):
        size = struct.calcsize(fmt)
        data = stream.read(size)
        if len(data) != size:
            raise AssertionError('Truncated worker payload')
        return struct.unpack(fmt, data)
    def utf():
        size, = read('>H')
        data = stream.read(size)
        if len(data) != size:
            raise AssertionError('Truncated string')
        # Only compare ASCII profile bytes; palette strings use Java modified UTF-8.
        return data
    magic, = read('>I')
    if magic != 0x444C4F31 or utf() != profile.encode('ascii'):
        raise AssertionError('Worker magic/profile')
    x, z, min_y, height, count = read('>iiiii')
    if (x, z, min_y, height) != (40, 0, -64, 384) or not 1 <= count <= 4096:
        raise AssertionError('Worker chunk header')
    palette = [utf() for _ in range(count)]
    total = 0
    for _ in range(256):
        runs, = read('>H')
        if not 1 <= runs <= height:
            raise AssertionError('Worker column count')
        top_expected = height
        for _ in range(runs):
            bottom, top, block_light, sky_light, block, biome = read('>HHBBHH')
            if not (0 <= bottom < top == top_expected and block_light <= 15 and sky_light <= 15 and block < count and biome < count):
                raise AssertionError('Worker column bounds or palette')
            top_expected = bottom
        if top_expected != 0:
            raise AssertionError('Worker incomplete column')
        total += runs
    if stream.read(1):
        raise AssertionError('Worker trailing bytes')
    return {'chunk': [x, z], 'columns': 256, 'runs': total, 'palette_entries': len(palette),
            'compressed_bytes': len(compressed), 'raw_bytes': len(raw), 'sha256': sha256(path)}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('mode', choices=('inactive', 'lab-coordinator', 'lab-worker'))
    parser.add_argument('--runtime', type=Path, required=True)
    args = parser.parse_args()
    runtime = args.runtime.resolve(strict=True)
    if not runtime.is_relative_to((ROOT / 'lab/packaged-runtimes').resolve()):
        raise RuntimeError('Runtime must be a dedicated packaged-runtimes child')
    official_args = runtime / 'libraries/net/neoforged/neoforge/21.1.264/win_args.txt'
    role = 'worker' if args.mode == 'lab-worker' else 'coordinator'
    directory = ROOT / 'lab' / role
    if 'eula=true' not in (directory / 'eula.txt').read_text(encoding='utf-8').splitlines():
        raise RuntimeError('Existing explicitly authorized lab EULA required; not written by test')
    if 'server-ip=127.0.0.1' not in (directory / 'server.properties').read_text(encoding='utf-8').splitlines():
        raise RuntimeError('Loopback server binding required')
    if (directory / 'dlod-lab.marker').read_text(encoding='utf-8').strip() != 'distributed-lod-lab-v1:' + role:
        raise RuntimeError('Existing correct lab marker required')
    mods = directory / 'mods'
    if not mods.is_dir() or any(mods.iterdir()):
        raise RuntimeError('Refusing nonempty or absent lab mods folder')
    mailbox = ROOT / 'lab/mailbox'
    if args.mode == 'lab-worker' and any(mailbox.iterdir()):
        raise RuntimeError('Worker test requires an empty existing lab mailbox')
    sources = [ROOT / 'build/libs/distributed-lod-prototype-0.1.1.jar',
               ROOT.parent / 'mods/DistantHorizons-3.5.0-1.21.1-fabric-neoforge.jar']
    for source in sources:
        with zipfile.ZipFile(source) as archive:
            if archive.testzip() is not None:
                raise RuntimeError('Corrupt JAR: ' + source.name)
    suffix = uuid.uuid4().hex[:10]
    evidence = directory / ('packaged-' + args.mode + '-' + suffix)
    evidence.mkdir()
    preserved = evidence / 'installed-mods'
    preserved.mkdir()
    world = 'packaged-world-' + suffix
    if (directory / world).exists():
        raise RuntimeError('Refusing existing world')
    # Make the installer's normal forgeserver launch independent of CWD libraries.
    tokens = shlex.split(official_args.read_text(encoding='utf-8'), comments=True)
    library_root = (runtime / 'libraries').as_posix()
    tokens = [token.replace('libraries/', library_root + '/') for token in tokens]
    tokens = [('-DlibraryDirectory=' + library_root) if token == '-DlibraryDirectory=libraries' else token for token in tokens]
    if 'forgeserver' not in tokens or any('dev' == token or 'forgeserverdev' in token or 'build/classes' in token for token in tokens):
        raise RuntimeError('Not a production server launch')
    quoted = lambda value: '"' + value.replace('\\', '\\\\').replace('"', '\\"') + '"'
    launch_args = evidence / 'production.args'
    launch_args.write_text('\n'.join(map(quoted, tokens)) + '\n', encoding='utf-8')
    vm = ['-Xms512M', '-Xmx2G', '-XX:ActiveProcessorCount=4',
          '-Xlog:class+load=info,class+init=info:file=' + evidence.name + '/classes.log']
    if args.mode != 'inactive':
        vm += ['-Ddlod.lab=true', '-Ddlod.role=' + role]
    if args.mode == 'lab-worker':
        vm.append('-Ddlod.mailbox=' + str(mailbox))
    env = dict(os.environ)
    for key in ('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS', 'MOD_CLASSES', 'CLASSPATH'):
        env.pop(key, None)
    command = [shutil.which('java')] + vm + ['@' + str(launch_args), '--nogui', '--world', world]
    installed = []
    child = None
    reader = None
    lines = []
    job = None
    output_file = None
    outcome = {'mode': args.mode, 'runtime': str(runtime), 'world': world, 'passed': False,
               'launch_target': 'forgeserver', 'dev_mod_classes': False, 'installed_mods': []}
    try:
        for source in sources:
            target = mods / source.name
            with source.open('rb') as src, target.open('xb') as dst:
                shutil.copyfileobj(src, dst)
            expected = sha256(source)
            installed.append((target, expected))
            if sha256(target) != expected:
                raise RuntimeError('Installed JAR hash mismatch')
            outcome['installed_mods'].append({'name': target.name, 'sha256': expected})
        child = subprocess.Popen(command, cwd=directory, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                 stderr=subprocess.STDOUT, text=True, encoding='utf-8', errors='replace', bufsize=1)
        outcome['pid'] = child.pid
        (evidence / 'process.json').write_text(json.dumps({'pid': child.pid, 'wrapper_pid': os.getpid(), 'command': command}, indent=2), encoding='utf-8')
        print('PACKAGED_PROCESS ' + json.dumps({'mode': args.mode, 'pid': child.pid, 'evidence': str(evidence)}), flush=True)
        def drain():
            with (evidence / 'output.log').open('x', encoding='utf-8') as log:
                for line in child.stdout:
                    lines.append(line)
                    log.write(line)
                    log.flush()
                    if any(word in line for word in ('DLOD_', 'Done (', 'There are', 'ERROR', 'FATAL')):
                        print(line.rstrip(), flush=True)
        reader = threading.Thread(target=drain, daemon=True)
        reader.start()
        expected = {'inactive': 'DLOD_INACTIVE reason=lab-not-enabled',
                    'lab-coordinator': 'DLOD_STARTED role=coordinator',
                    'lab-worker': 'DLOD_WORKER_WAITING'}[args.mode]
        def wait_for(predicate, timeout):
            end = time.monotonic() + timeout
            while time.monotonic() < end:
                if child.poll() is not None:
                    raise RuntimeError('Owned server exited before test completed')
                if predicate():
                    return
                time.sleep(.25)
            raise TimeoutError('Owned packaged server test timed out')
        wait_for(lambda: expected in ''.join(lines) and 'Done (' in ''.join(lines), 180)
        if args.mode == 'lab-worker':
            profile = re.search(r'DLOD_STARTED role=worker profile=([0-9a-f]{64})', ''.join(lines)).group(1)
            token = str(uuid.uuid4())
            job = mailbox / (token + '.job')
            output_file = mailbox / (token + '.bin')
            (evidence / 'worker-request.txt').write_text(profile + ',40,0', encoding='utf-8')
            # Publish only a complete request to the worker's polling loop.
            staging = evidence / (token + '.request')
            staging.write_text(profile + ',40,0', encoding='utf-8')
            staging.rename(job)
            wait_for(lambda: output_file.is_file() and 'DLOD_WORKER_DONE 40,0' in ''.join(lines), 180)
            outcome['worker_result'] = validate_result(output_file, profile)
            output_file.rename(evidence / 'worker-result.bin')
        child.stdin.write('list\nsave-all flush\nstop\n')
        child.stdin.flush()
        child.wait(timeout=90)
        reader.join(timeout=10)
        text = ''.join(lines)
        if child.returncode != 0 or 'There are 0 of a max of' not in text or 'FATAL' in text:
            raise AssertionError('Packaged server did not complete cleanly')
        if not (directory / world / 'level.dat').is_file() or world not in text or 'Saving chunks for level' not in text:
            raise AssertionError('New world save not verified')
        classes = (evidence / 'classes.log').read_text(encoding='utf-8', errors='replace').splitlines()
        loads = [line for line in classes if '[class,load]' in line and 'local.distributedlod.' in line]
        if not any('local.distributedlod.DistributedLod source:' in line and sources[0].name in line for line in loads):
            raise AssertionError('Addon class origin is not verified as packaged JAR')
        if any('build/classes/' in line.replace('\\', '/') for line in loads):
            raise AssertionError('Dev addon classes loaded')
        initialized = [name for name in LAB_CLASSES if any('Initializing' in line and ('local/distributedlod/' + name + "'") in line for line in classes)]
        if args.mode == 'inactive' and (initialized or 'DLOD_LAB_ENABLED' in text or 'DLOD_STARTED' in text):
            raise AssertionError('Inactive packaged mod activated lab behavior')
        if args.mode != 'inactive' and 'LabRuntime' not in initialized:
            raise AssertionError('Active packaged mod did not initialize runtime')
        if args.mode == 'lab-worker' and 'Worker' not in initialized:
            raise AssertionError('Packaged worker not initialized')
        outcome.update({'passed': True, 'exit_code': child.returncode, 'lab_classes_initialized': initialized,
                        'addon_class_loads': loads, 'readiness_console_and_save': True})
        print('PACKAGED_SMOKE_PASS ' + json.dumps({k: v for k, v in outcome.items() if k != 'addon_class_loads'}), flush=True)
    except BaseException as exc:
        outcome['error'] = repr(exc)
        raise
    finally:
        if child is not None and child.poll() is None:
            try:
                child.stdin.write('stop\n')
                child.stdin.flush()
                child.wait(timeout=40)
            except (OSError, subprocess.TimeoutExpired):
                child.terminate()
                child.wait(timeout=20)
        if reader is not None:
            reader.join(timeout=10)
        # Preserve only our files; never overwrite another run's files.
        if child is None or child.poll() is not None:
            for target, expected in installed:
                if target.is_file() and sha256(target) == expected:
                    target.rename(preserved / target.name)
                else:
                    outcome['cleanup_warning'] = 'Installed JAR changed; not relocated: ' + str(target)
            for pending in (job, output_file):
                if pending is not None and pending.is_file():
                    pending.rename(evidence / pending.name)
        outcome['exit_code'] = child.returncode if child is not None else None
        (evidence / 'result.json').write_text(json.dumps(outcome, indent=2), encoding='utf-8')
        print('PACKAGED_EVIDENCE ' + str(evidence / 'result.json'), flush=True)


if __name__ == '__main__':
    main()
