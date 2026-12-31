"""Fill verified production-client dependencies from caches or official metadata URLs."""
from pathlib import Path
import argparse
import hashlib
import json
import shutil
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parent.parent
CACHE = ROOT.parent / 'virtual-ores/.gradle-user-home/caches'


def allowed(entry):
    rules = entry.get('rules', [])
    value = not rules
    for rule in rules:
        os_rule = rule.get('os', {})
        if os_rule.get('name', 'windows') != 'windows':
            continue
        if os_rule.get('arch', 'amd64') not in ('amd64', 'x86_64'):
            continue
        if rule.get('features'):
            continue
        value = rule['action'] == 'allow'
    return value


def libraries(runtime):
    vanilla = json.loads((runtime / 'versions/1.21.1/1.21.1.json').read_text(encoding='utf-8'))
    neo = json.loads((runtime / 'versions/neoforge-21.1.264/neoforge-21.1.264.json').read_text(encoding='utf-8'))
    selected = {}
    for entry in vanilla['libraries'] + neo['libraries']:
        if allowed(entry):
            parts = entry['name'].split(':')
            key = ':'.join(parts[:2] + parts[3:])
            selected[key] = entry
    return list(selected.values())


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--runtime', type=Path, required=True)
    args = parser.parse_args()
    runtime = args.runtime.resolve(strict=True)
    for entry in libraries(runtime):
        artifact = entry['downloads']['artifact']
        target = (runtime / 'libraries' / artifact['path']).resolve()
        if not target.is_relative_to((runtime / 'libraries').resolve()):
            raise RuntimeError('Invalid library path')
        expected = artifact.get('sha1')
        def valid(path):
            return path.is_file() and (not expected or hashlib.sha1(path.read_bytes()).hexdigest() == expected)
        if target.exists():
            if not valid(target):
                raise RuntimeError('Existing library hash mismatch: ' + str(target))
            continue
        if not expected:
            raise RuntimeError('Missing generated installer output: ' + str(target))
        parts = entry['name'].split(':')
        candidates = (CACHE / 'modules-2/files-2.1' / parts[0] / parts[1] / parts[2]).glob('*/' + target.name)
        source = next((p for p in candidates if valid(p)), None)
        if source is None:
            url = artifact['url']
            if not url.startswith(('https://libraries.minecraft.net/', 'https://maven.neoforged.net/')):
                raise RuntimeError('Unapproved dependency host')
            download = ROOT / '.downloads' / ('client-library-' + uuid.uuid4().hex[:10])
            download.mkdir()
            source = download / 'artifact.jar'
            print('CLIENT_LIBRARY_FETCH ' + entry['name'], flush=True)
            request = urllib.request.Request(url, headers={'User-Agent': 'LocalRuntimeSetup/1.0'})
            with urllib.request.urlopen(request, timeout=90) as response, source.open('xb') as output:
                shutil.copyfileobj(response, output)
            if not valid(source):
                raise RuntimeError('Downloaded library hash mismatch')
        target.parent.mkdir(parents=True, exist_ok=True)
        with source.open('rb') as src, target.open('xb') as dst:
            shutil.copyfileobj(src, dst)
    print('CLIENT_DEPENDENCIES_READY count=' + str(len(libraries(runtime))), flush=True)


if __name__ == '__main__':
    main()
