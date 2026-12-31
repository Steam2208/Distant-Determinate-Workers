"""Run/drive/stop one owned server to verify inactive or explicit-lab activation.
Uses the already-authorized coordinator EULA; never opens the previous test world.
"""
from pathlib import Path
import argparse
import json
import os
import shutil
import subprocess
import threading
import time
import uuid

ROOT=Path(__file__).resolve().parent.parent

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('mode',choices=('inactive','lab-coordinator'))
    args=parser.parse_args()
    directory=ROOT/'lab/coordinator'
    eula=directory/'eula.txt'
    if not eula.is_file() or 'eula=true' not in eula.read_text(encoding='utf-8').splitlines():
        raise RuntimeError('Existing authorized coordinator EULA is required; no EULA file is written')
    props=(directory/'server.properties').read_text(encoding='utf-8').splitlines()
    if 'server-ip=127.0.0.1' not in props:
        raise RuntimeError('Refusing a server that is not explicitly bound to loopback')
    suffix=uuid.uuid4().hex[:10]
    evidence=directory/f'safety-{args.mode}-{suffix}'
    evidence.mkdir()
    world=f'safety-world-{suffix}'
    if (directory/world).exists():raise RuntimeError('Refusing an existing world')
    dev=ROOT/'build/moddev'
    manifest=json.loads((dev/'coordinatorLaunch.json').read_text(encoding='utf-8'))
    if not manifest['classpath']:raise RuntimeError('Run writeLaunchManifests first')
    vm=(dev/'coordinatorRunVmArgs.txt').read_text(encoding='utf-8').splitlines()
    if args.mode=='inactive':vm=[line for line in vm if not line.startswith('-Ddlod.')]
    vm.append(f'-Xlog:class+init=info:file={evidence.name}/class-init.log')
    vm.extend(['-cp','"'+manifest['classpath'].replace('\\','/')+'"'])
    vm_file=evidence/'runtime.args'
    vm_file.write_text('\n'.join(vm)+'\n',encoding='utf-8')
    env=dict(os.environ)
    for key in ('JAVA_TOOL_OPTIONS','JDK_JAVA_OPTIONS','_JAVA_OPTIONS'):env.pop(key,None)
    env['MOD_CLASSES']=manifest.get('modClasses') or os.pathsep.join('distributedlod%%'+str(p) for p in [ROOT/'build/classes/java/main',ROOT/'build/resources/main'])
    command=[shutil.which('java'),'@'+str(vm_file),'@'+str(dev/'coordinatorRunProgramArgs.txt'),'--world',world]
    lines=[]
    child=subprocess.Popen(command,cwd=directory,env=env,stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,encoding='utf-8',errors='replace',bufsize=1)
    (evidence/'process.json').write_text(json.dumps({'pid':child.pid,'wrapper_pid':os.getpid(),'mode':args.mode,'world':world}),encoding='utf-8')
    print(f'SAFETY_PROCESS mode={args.mode} pid={child.pid} evidence={evidence}',flush=True)
    def drain():
        with (evidence/'output.log').open('x',encoding='utf-8') as log:
            for line in child.stdout:
                lines.append(line);log.write(line);log.flush()
                if any(s in line for s in ('DLOD_','Done (','There are','ERROR','FATAL')):print(line.rstrip(),flush=True)
    reader=threading.Thread(target=drain,daemon=True);reader.start()
    try:
        end=time.monotonic()+120
        expected='DLOD_INACTIVE reason=lab-not-enabled' if args.mode=='inactive' else 'DLOD_STARTED role=coordinator'
        while time.monotonic()<end:
            output=''.join(lines)
            if expected in output and 'Done (' in output:break
            if child.poll() is not None:raise RuntimeError('Server exited before readiness')
            time.sleep(.25)
        else:raise TimeoutError('Server readiness timed out')
        child.stdin.write('list\nsave-all flush\nstop\n');child.stdin.flush()
        child.wait(timeout=60)
        reader.join(timeout=5)
        output=''.join(lines)
        if child.returncode!=0 or 'There are 0 of a max of' not in output or 'FATAL' in output:
            raise AssertionError('Server did not complete cleanly; inspect output.log')
        init=(evidence/'class-init.log').read_text(encoding='utf-8',errors='replace')
        lab_classes=('LabRuntime','ClientHooks','Worker','LabChecks','Protocol')
        initialized=[name for name in lab_classes if any('Initializing' in line and ('local/distributedlod/'+name+"'") in line for line in init.splitlines())]
        if args.mode=='inactive' and (initialized or 'DLOD_STARTED' in output or 'DLOD_LAB_ENABLED' in output):
            raise AssertionError('Inactive launch initialized lab behavior: '+str(initialized))
        if args.mode=='lab-coordinator' and 'LabRuntime' not in initialized:
            raise AssertionError('Explicit lab did not initialize runtime')
        result={'mode':args.mode,'pid':child.pid,'exit_code':child.returncode,'world':world,'readiness_and_list_passed':True,'lab_classes_initialized':initialized,'passed':True}
        (evidence/'result.json').write_text(json.dumps(result,indent=2),encoding='utf-8')
        print('SAFETY_SMOKE_PASS '+json.dumps(result),flush=True)
    finally:
        if child.poll() is None:
            try:
                child.stdin.write('stop\n');child.stdin.flush();child.wait(timeout=30)
            except (OSError,subprocess.TimeoutExpired):
                child.terminate();child.wait(timeout=15)
        reader.join(timeout=5)

if __name__=='__main__':main()
