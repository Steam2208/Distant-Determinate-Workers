"""Emit selected new events from the four test JVMs. Read-only monitor."""
from pathlib import Path
import time
ROOT=Path(__file__).resolve().parent.parent
positions={}
end=time.monotonic()+1200
while time.monotonic()<end:
    for role in ('coordinator','worker','client-a','client-b'):
        path=ROOT/'lab'/role/'launcher-output.log'
        if not path.exists():continue
        pos=positions.get(role,0)
        if path.stat().st_size<pos:pos=0
        with path.open('r',encoding='utf-8',errors='replace') as stream:
            stream.seek(pos)
            for line in stream:
                if any(word in line for word in ('DLOD_','Done (','ERROR','FATAL','logged in with entity','joined the game')):
                    print(role+': '+line.strip(),flush=True)
            positions[role]=stream.tell()
    time.sleep(.5)
