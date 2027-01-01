"""Wait for the lab's end-to-end readiness, then request in-game screenshots."""
from pathlib import Path
import argparse
import json
import time


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--run', type=Path, required=True)
    args = parser.parse_args()
    run = args.run.resolve()
    deadline = time.monotonic() + 540
    while time.monotonic() < deadline:
        failed = run / 'failed.json'
        if failed.is_file():
            raise RuntimeError(failed.read_text(encoding='utf-8'))
        ready = run / 'ready.json'
        if ready.is_file():
            result = json.loads(ready.read_text(encoding='utf-8'))
            client_roles = [r for r in result['state']['directories'] if r == 'contributor' or r.startswith('viewer')]
            for role in client_roles:
                directory = Path(result['state']['directories'][role])
                with (directory / 'dlod-control.txt').open('x', encoding='utf-8') as control:
                    control.write('screenshot')
            while time.monotonic() < deadline:
                screenshots = {role: list((Path(result['state']['directories'][role]) / 'screenshots').glob('*.png'))
                               for role in client_roles}
                if all(screenshots.values()):
                    print('INTERACTIVE_VERIFIED ' + json.dumps({'accepted': result['accepted'],
                        'imports': result['client_imports'], 'acks': result['acks'],
                        'screenshots': {k: str(v[-1]) for k, v in screenshots.items()}}, indent=2), flush=True)
                    return
                time.sleep(.5)
            raise TimeoutError('In-game screenshots not produced')
        time.sleep(1)
    raise TimeoutError('Interactive startup timed out; inspect run logs')


if __name__ == '__main__':
    main()
