"""Launch a prepared dev JVM directly, avoiding Gradle project locks between roles.
Keeps child attached to the harness-tracked wrapper; controls only this child.
"""
from pathlib import Path
import argparse
import os
import queue
import shutil
import subprocess
import threading
import time
import json

ROOT = Path(__file__).resolve().parent.parent
ROLES = {'coordinator':'coordinator','worker':'worker','clientA':'client-a','clientB':'client-b'}

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('role', choices=ROLES)
    args = parser.parse_args()
    role = args.role
    directory = ROOT / 'lab' / ROLES[role]
    dev = ROOT / 'build' / 'moddev'
    vm = dev / f'{role}RunVmArgs.txt'
    prog = dev / f'{role}RunProgramArgs.txt'
    env = dict(os.environ)
    manifest=json.loads((dev/f'{role}Launch.json').read_text(encoding='utf-8'))
    if not manifest.get('classpath'):
        raise RuntimeError('Empty runtime classpath; run Gradle writeLaunchManifests first')
    env['MOD_CLASSES'] = manifest.get('modClasses') or os.pathsep.join('distributedlod%%' + str(p) for p in [ROOT/'build/classes/java/main',ROOT/'build/resources/main'])
    # Keep the long runtime classpath in an argfile to avoid Windows command-line limits.
    classpath_args=directory/'runtime-classpath.args'
    classpath_args.write_text('-cp\n"'+manifest['classpath'].replace('\\','/')+'"\n',encoding='utf-8')
    command = [shutil.which('java'), '@'+str(vm), '@'+str(classpath_args), '@'+str(prog)]
    output = directory / 'launcher-output.log'
    with output.open('a',encoding='utf-8') as log:
        child = subprocess.Popen(command,cwd=directory,env=env,stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,encoding='utf-8',errors='replace',bufsize=1)
        (directory/'process.json').write_text(json.dumps({'pid':child.pid,'role':role,'wrapper_pid':os.getpid()}),encoding='utf-8')
        print(f'LAB_PROCESS role={role} pid={child.pid}',flush=True)
        def read_output():
            for line in child.stdout:
                log.write(line);log.flush()
                print(line.rstrip(),flush=True)
        thread=threading.Thread(target=read_output,daemon=True);thread.start()
        console=directory/'console-command.txt'
        try:
            while child.poll() is None:
                if console.exists():
                    text=console.read_text(encoding='utf-8');console.unlink()
                    if role in ('coordinator','worker'):
                        child.stdin.write(text.rstrip()+'\n');child.stdin.flush()
                time.sleep(.25)
            thread.join(timeout=3)
            raise SystemExit(child.returncode)
        except KeyboardInterrupt:
            if child.poll() is None:
                if role in ('coordinator','worker'):
                    child.stdin.write('stop\n');child.stdin.flush()
                    try:child.wait(timeout=30)
                    except subprocess.TimeoutExpired:child.terminate()
                else:child.terminate()
            raise

if __name__=='__main__':
    main()
