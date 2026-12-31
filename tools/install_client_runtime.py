"""Prepare a separate production client runtime; no real launcher accounts touched."""
from pathlib import Path
import argparse
import importlib.util
import json
import os
import shutil
import subprocess
import uuid
import zipfile

ROOT = Path(__file__).resolve().parent.parent
CACHE = ROOT.parent / 'virtual-ores/.gradle-user-home/caches'


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--installer', type=Path, required=True)
    parser.add_argument('--server-runtime', type=Path, required=True)
    args = parser.parse_args()
    spec = importlib.util.spec_from_file_location('packaged_install', ROOT / 'tools/install_packaged_runtime.py')
    helper = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(helper)
    installer = args.installer.resolve(strict=True)
    with zipfile.ZipFile(installer) as archive:
        profile = json.loads(archive.read('install_profile.json'))
        version = json.loads(archive.read('version.json'))
    manifest = json.loads((CACHE / 'neoformruntime/artifacts/minecraft_1.21.1_version_manifest.json').read_text(encoding='utf-8'))
    runtime = ROOT / 'lab/packaged-runtimes' / ('client-21.1.264-' + uuid.uuid4().hex[:10])
    runtime.mkdir()
    libraries = runtime / 'libraries'
    libraries.mkdir()
    copied = set()
    for entry in profile['libraries'] + version['libraries'] + manifest['libraries']:
        artifact = entry.get('downloads', {}).get('artifact', {})
        relative, expected = artifact.get('path'), artifact.get('sha1')
        if not relative or not expected or relative in copied:
            continue
        target = (libraries / relative).resolve()
        if not target.is_relative_to(libraries.resolve()):
            raise RuntimeError('Library path outside runtime')
        group, name, release, *_ = entry['name'].split(':')
        candidates = [args.server_runtime / 'libraries' / relative]
        candidates.extend((CACHE / 'modules-2/files-2.1' / group / name / release).glob('*/' + target.name))
        source = next((p for p in candidates if p.is_file() and helper.digest(p, 'sha1') == expected), None)
        if source:
            target.parent.mkdir(parents=True, exist_ok=True)
            with source.open('rb') as src, target.open('xb') as dst:
                shutil.copyfileobj(src, dst)
            copied.add(relative)
    vanilla = runtime / 'versions/1.21.1'
    vanilla.mkdir(parents=True)
    source = CACHE / 'neoformruntime/artifacts/minecraft_1.21.1_client.jar'
    if helper.digest(source, 'sha1') != manifest['downloads']['client']['sha1']:
        raise RuntimeError('Vanilla client cache hash mismatch')
    shutil.copyfile(source, vanilla / '1.21.1.jar')
    (vanilla / '1.21.1.json').write_text(json.dumps(manifest), encoding='utf-8')
    (runtime / 'launcher_profiles.json').write_text('{"profiles":{}}', encoding='utf-8')
    env = dict(os.environ)
    for name in ('MOD_CLASSES', 'CLASSPATH', 'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS'):
        env.pop(name, None)
    command = [shutil.which('java'), '-Djava.awt.headless=true', '-jar', str(installer), '--installClient', str(runtime)]
    print('CLIENT_RUNTIME_INSTALLING ' + str(runtime), flush=True)
    with (runtime / 'install.log').open('x', encoding='utf-8') as log:
        child = subprocess.Popen(command, cwd=ROOT, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                 text=True, encoding='utf-8', errors='replace')
        for line in child.stdout:
            log.write(line)
            log.flush()
            if any(word in line.lower() for word in ('error', 'failed', 'success')):
                print(line.rstrip(), flush=True)
        code = child.wait()
    if code != 0:
        raise RuntimeError('Client installer failed: ' + str(runtime / 'install.log'))
    metadata = runtime / 'versions' / version['id'] / (version['id'] + '.json')
    if not metadata.is_file():
        raise RuntimeError('Installed client metadata missing')
    (runtime / 'installed-client.json').write_text(json.dumps({'runtime': str(runtime), 'metadata': str(metadata),
        'installer_sha256': helper.digest(installer, 'sha256'), 'exit_code': code}, indent=2), encoding='utf-8')
    print('CLIENT_RUNTIME_READY ' + str(runtime), flush=True)


if __name__ == '__main__':
    main()
