"""Create new disposable loopback lab. Never modifies the parent instance."""
from pathlib import Path
import argparse

ROOT = Path(__file__).resolve().parent.parent

def mark_lab(directory, role):
    marker = directory / 'dlod-lab.marker'
    expected = 'distributed-lod-lab-v1:' + role
    if marker.exists():
        if marker.read_text(encoding='utf-8').strip() != expected:
            raise RuntimeError(f'Wrong existing lab marker; refusing to overwrite: {marker}')
    else:
        with marker.open('x', encoding='utf-8') as stream:
            stream.write(expected + '\n')

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--accept-eula', action='store_true', help='Only after explicit user acceptance')
    args = parser.parse_args()
    for role, port in [('coordinator', 25575), ('worker', 25576)]:
        directory = ROOT / 'lab' / role
        directory.mkdir(parents=True, exist_ok=True)
        mark_lab(directory, role)
        props = directory / 'server.properties'
        if props.exists():
            print(f'Preserving existing lab configuration: {props}')
        else:
            props.write_text(f'''server-ip=127.0.0.1
server-port={port}
online-mode=false
enable-query=false
enable-rcon=false
level-name=world
level-seed=63182641025
level-type=minecraft:normal
generate-structures=true
view-distance=2
simulation-distance=2
spawn-protection=0
max-players={4 if role == 'coordinator' else 0}
gamemode=creative
force-gamemode=true
difficulty=peaceful
allow-flight=true
sync-chunk-writes=false
max-tick-time=180000
motd=Disposable distributed LOD lab
''', encoding='utf-8')
        if args.accept_eula:
            eula = directory / 'eula.txt'
            if eula.exists():
                print(f'Preserving existing EULA file: {eula}')
            else:
                eula.write_text('# Accepted explicitly by user for this disposable lab.\neula=true\n', encoding='utf-8')
    for name in ('client-a', 'client-b'):
        directory = ROOT / 'lab' / name
        directory.mkdir(parents=True, exist_ok=True)
        mark_lab(directory, 'client')
        options = directory / 'options.txt'
        if options.exists():
            print(f'Preserving existing client options: {options}')
            continue
        options.write_text('''version:3955
renderDistance:6
simulationDistance:5
maxFps:30
enableVsync:false
soundCategory_master:0.0
pauseOnLostFocus:false
onboardAccessibility:false
cloudStatus:0
graphicsMode:0
''', encoding='utf-8')
    (ROOT / 'lab' / 'mailbox').mkdir(exist_ok=True)
    print('LAB_PREPARED loopback only; original instance untouched')

if __name__ == '__main__':
    main()
