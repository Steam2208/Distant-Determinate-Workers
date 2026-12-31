"""Install an official NeoForge runtime into a new lab-only directory.
Does not accept EULA, start Minecraft, or modify the original instance.
Run with python -I; installer is an explicit argument, not a script search path.
"""
from pathlib import Path
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import uuid
import zipfile

ROOT = Path(__file__).resolve().parent.parent
VERSION = '21.1.264'
CACHE = ROOT.parent / 'virtual-ores/.gradle-user-home/caches'


def digest(path, algorithm):
    result = hashlib.new(algorithm)
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            result.update(block)
    return result.hexdigest()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--installer', type=Path, required=True)
    args = parser.parse_args()
    installer = args.installer.resolve(strict=True)
    with zipfile.ZipFile(installer) as archive:
        if archive.testzip() is not None:
            raise RuntimeError('Corrupt installer archive')
        profile = json.loads(archive.read('install_profile.json'))
        version = json.loads(archive.read('version.json'))
    if profile['minecraft'] != '1.21.1' or VERSION not in profile['version']:
        raise RuntimeError('Unexpected installer version')
    parent = ROOT / 'lab/packaged-runtimes'
    parent.mkdir(exist_ok=True)
    runtime = parent / ('neoforge-' + VERSION + '-' + uuid.uuid4().hex[:10])
    runtime.mkdir()
    libraries = runtime / 'libraries'
    libraries.mkdir()
    reused = []
    # Seed only exact artifacts whose SHA-1 matches installer metadata.
    # This checks cached-file identity, not authenticity of the installer.
    for entry in profile['libraries'] + version.get('libraries', []):
        artifact = entry.get('downloads', {}).get('artifact', {})
        relative = artifact.get('path')
        expected = artifact.get('sha1')
        if not relative or not expected:
            continue
        target = (libraries / relative).resolve()
        if not target.is_relative_to(libraries.resolve()):
            raise RuntimeError('Library path outside runtime')
        group, name, release, *_ = entry['name'].split(':')
        if target.exists():
            continue
        candidates = (CACHE / 'modules-2/files-2.1' / group / name / release).glob('*/' + target.name)
        source = next((p for p in candidates if digest(p, 'sha1') == expected), None)
        if source:
            target.parent.mkdir(parents=True, exist_ok=True)
            with source.open('rb') as src, target.open('xb') as dst:
                shutil.copyfileobj(src, dst)
            reused.append(relative)
    # Reuse Mojang's original server bundle, not a patched development artifact.
    bundle = CACHE / 'neoformruntime/artifacts/minecraft_1.21.1_server.jar'
    manifest = CACHE / 'neoformruntime/artifacts/minecraft_1.21.1_version_manifest.json'
    if bundle.is_file() and manifest.is_file():
        download = json.loads(manifest.read_text(encoding='utf-8'))['downloads']['server']
        relative = Path('net/minecraft/server/1.21.1/server-1.21.1.jar')
        target = libraries / relative
        if not target.exists() and digest(bundle, 'sha1') == download['sha1']:
            target.parent.mkdir(parents=True, exist_ok=True)
            with bundle.open('rb') as src, target.open('xb') as dst:
                shutil.copyfileobj(src, dst)
            reused.append(relative.as_posix())
    env = dict(os.environ)
    for key in ('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS', 'MOD_CLASSES'):
        env.pop(key, None)
    command = [shutil.which('java'), '-Djava.awt.headless=true', '-jar', str(installer), '--installServer', str(runtime)]
    evidence = {'runtime': str(runtime), 'installer_sha256': digest(installer, 'sha256'), 'reused_libraries': reused}
    (runtime / 'install-input.json').write_text(json.dumps(evidence, indent=2), encoding='utf-8')
    print('PACKAGED_RUNTIME_INSTALLING ' + str(runtime), flush=True)
    with (runtime / 'install.log').open('x', encoding='utf-8') as log:
        child = subprocess.Popen(command, cwd=ROOT, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                 text=True, encoding='utf-8', errors='replace')
        print('INSTALLER_PID ' + str(child.pid), flush=True)
        for line in child.stdout:
            log.write(line)
            log.flush()
            if any(word in line.lower() for word in ('error', 'failed', 'success', 'installing server')):
                print(line.rstrip(), flush=True)
        code = child.wait()
    evidence['exit_code'] = code
    evidence['win_args'] = str(libraries / 'net/neoforged/neoforge' / VERSION / 'win_args.txt')
    if code != 0 or not Path(evidence['win_args']).is_file():
        raise RuntimeError('NeoForge installation failed; inspect ' + str(runtime / 'install.log'))
    (runtime / 'installed.json').write_text(json.dumps(evidence, indent=2), encoding='utf-8')
    print('PACKAGED_RUNTIME_READY ' + str(runtime), flush=True)


if __name__ == '__main__':
    main()
