"""Exercise a dynamic packaged lab after handshake, then leave it available for manual play.
Moves only the lab's LodViewer through the supervisor command mailbox, never a real save.
"""
from pathlib import Path
import argparse
import json
import re
import time

ROOT = Path(__file__).resolve().parent.parent


def text(path):
    return path.read_text(encoding='utf-8', errors='replace') if path.is_file() else ''


def write_new(path, value):
    with path.open('x', encoding='utf-8') as stream:
        stream.write(value)


def coordinates(log, marker):
    return {(int(x), int(z)) for x, z in re.findall(re.escape(marker) + r' (-?\d+),(-?\d+)', log)}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--run', type=Path, required=True)
    args = parser.parse_args()
    run = args.run.resolve(strict=True)
    if run.parent != (ROOT / 'lab').resolve() or not run.name.startswith('interactive-'):
        raise ValueError('Only a dedicated interactive lab is allowed')
    deadline = time.monotonic() + 900
    while not (run / 'ready.json').is_file():
        if (run / 'failed.json').exists() or (run / 'stopped.json').exists():
            raise RuntimeError('Lab failed or stopped before readiness')
        if time.monotonic() >= deadline:
            raise TimeoutError('Lab did not become ready')
        time.sleep(1)
    initial = json.loads((run / 'ready.json').read_text())
    if initial['state']['version'] != '0.2.0' or initial['state']['scheduler'] != 'dynamic':
        raise ValueError('Dynamic 0.2.0 required')
    viewer = Path(initial['state']['directories']['viewer'])
    while not list((viewer / 'screenshots').glob('*.png')):
        if time.monotonic() >= deadline:
            raise TimeoutError('Initial GUI screenshot missing')
        time.sleep(.5)
    before = {role: text(run / (role + '.log')) for role in ('coordinator', 'viewer')}
    # Chunk 32 lies outside the initial radius-12 square at chunk 0.
    write_new(run / 'commands/coordinator-dynamic-movement.txt',
              'tp LodViewer 512.5 140 24.5 -90 15\nlist\n')
    print('DYNAMIC_MOVEMENT_SENT viewerChunk=32,1', flush=True)
    end = time.monotonic() + 300
    while time.monotonic() < end:
        if (run / 'failed.json').exists() or (run / 'stopped.json').exists():
            raise RuntimeError('Lab stopped during movement check')
        logs = {role: text(run / (role + '.log'))[len(before[role]):] for role in before}
        accepted = coordinates(logs['coordinator'], 'DLOD_ACCEPTED')
        imported = coordinates(logs['viewer'], 'DLOD_IMPORTED')
        fresh = sorted(p for p in accepted & imported if 20 <= p[0] <= 44 and -11 <= p[1] <= 13)
        if len(fresh) >= 4:
            break
        time.sleep(1)
    else:
        raise TimeoutError('No four fresh worker imports around moved viewer')
    old_images = set((viewer / 'screenshots').glob('*.png'))
    write_new(viewer / 'dlod-control.txt', 'screenshot')
    end = time.monotonic() + 30
    while time.monotonic() < end:
        images = set((viewer / 'screenshots').glob('*.png')) - old_images
        if images:
            break
        time.sleep(.5)
    else:
        raise TimeoutError('Post-movement in-game screenshot missing')
    result = {'version': '0.2.0', 'initial': {'accepted': initial['accepted'],
              'imports': initial['client_imports'], 'acks': initial['acks']},
              'movement': {'viewer_blocks': [512.5, 140, 24.5], 'fresh_accepted_and_imported': fresh},
              'screenshot': str(sorted(images)[-1]),
              'scope': 'Live task/result/import after movement; not proof of complete rendered coverage or real-chunk race safety'}
    write_new(run / 'dynamic-movement-check.json', json.dumps(result, indent=2))
    print('DYNAMIC_MOVEMENT_PASS ' + json.dumps(result, indent=2), flush=True)


if __name__ == '__main__':
    main()
