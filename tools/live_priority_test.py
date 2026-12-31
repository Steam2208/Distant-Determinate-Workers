"""Bounded local-lab priority check. Controls only the disposable coordinator/viewer."""
from pathlib import Path
import json
import time
ROOT=Path(__file__).resolve().parent.parent/'lab'
LOG=ROOT/'client-b/launcher-output.log'

def wait_for(test,timeout=90):
    end=time.monotonic()+timeout
    while time.monotonic()<end:
        result=test()
        if result:return result
        time.sleep(.5)
    raise TimeoutError('local lab condition did not complete')

def control(role,command):
    name='console-command.txt' if role=='coordinator' else 'dlod-control.txt'
    path=ROOT/role/name
    wait_for(lambda:not path.exists(),10)
    with path.open('x',encoding='utf-8') as f:f.write(command)
    wait_for(lambda:not path.exists(),20)

def text():return LOG.read_text(encoding='utf-8',errors='replace')

def probe():
    offset=len(text())
    control('client-b','probe-target')
    def result():
        new=text()[offset:]
        if 'DLOD_LAB_CALLBACK_FAILED' in new or 'DLOD_CONTROL_FAILED' in new or 'DLOD_LAB_PROBE_FAILED' in new:
            raise RuntimeError(new)
        return next((line for line in new.splitlines() if 'DLOD_LAB_PROBE chunk=' in line),None)
    line=wait_for(result,30)
    print(line,flush=True)
    return line

def main():
    wait_for(lambda:text().count('DLOD_HANDSHAKE role=viewer')>=3,120)
    baseline=probe()
    if 'gold=absent' not in baseline or 'stages={5=256}' not in baseline:
        raise AssertionError('unexpected baseline: '+baseline)
    control('coordinator','forceload add 640 0 655 15\nfill 640 180 0 655 180 15 minecraft:gold_block\ntp LodViewer 644.5 190 4.5 0 60')
    real=None
    for attempt in range(20):
        time.sleep(2)
        line=probe()
        if 'gold=absent' not in line and 'gold_block' in line:
            real=line;break
    if real is None:raise AssertionError('real gold change did not reach DH')
    control('coordinator','tp LodViewer 480.5 200 32.5 -90 6\nforceload remove 640 0 655 15')
    offset=len(text())
    control('client-b','replay-target')
    wait_for(lambda:'DLOD_IMPORTED 40,0 ' in text()[offset:],60)
    after=probe()
    if 'gold=absent' in after or 'gold_block' not in after:raise AssertionError('late preliminary result removed real gold')
    stages=lambda s:s.split('stages=',1)[1].split(' gold=',1)[0]
    if stages(real)!=stages(after):raise AssertionError('stages changed after stale replay')
    control('client-b','screenshot')
    result={'baseline_after_client_restart':baseline,'after_real_change':real,'after_local_stale_replay':after,'scope':'Client-side DH same-detail merge. Replay enters local IMPORT handler, not server RESULT validation. Not complete parent/server restart proof.'}
    out=ROOT/'live-priority-evidence.json'
    with out.open('x',encoding='utf-8') as f:json.dump(result,f,indent=2)
    print('DLOD_LIVE_PRIORITY_PASS',flush=True)

if __name__=='__main__':main()
