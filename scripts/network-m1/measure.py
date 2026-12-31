# SPDX-License-Identifier: AGPL-3.0-or-later
"""Isolated emulator only. Each invocation starts a fresh app, then repeats once."""
import argparse
import json
import re
import subprocess
import time

parser=argparse.ArgumentParser()
parser.add_argument('--serial', default='emulator-5588')
parser.add_argument('--local', action='store_true',help='use the emulator Whisper Tiny model offline')
parser.add_argument('--runs', type=int,default=5)
parser.add_argument('--asr-only', action='store_true',help='measure the network transcription route only')
args=parser.parse_args()
adb=['adb','-s',args.serial]
pkg='com.beyondchenlin.bkcut.synctest'
assert re.fullmatch(r'emulator-\d+',args.serial)
avd=subprocess.check_output(adb+['emu','avd','name']).decode().splitlines()[0]
assert avd=='BKCutM0' or (args.local and avd=='BKCutM0Relay')

def distance(a,b):
    prev=list(range(len(b)+1))
    for i,x in enumerate(a,1):
        row=[i]
        for j,y in enumerate(b,1):
            row.append(min(row[-1]+1,prev[j]+1,prev[j-1]+(x!=y)))
        prev=row
    return prev[-1]

for n in range(args.runs):
    phase='qa-local' if args.local else 'qa-asr' if args.asr_only else 'qa-bench'
    proc=subprocess.Popen(adb+['shell','am','instrument','-w','-e','phase',phase,
                               pkg+'/app.concat.editor.generation.Probe'],stdout=subprocess.PIPE)
    peak=0
    while proc.poll() is None:
        sample=subprocess.run(adb+['shell','run-as '+pkg+' cat /proc/$(pidof '+pkg+')/status'],
                              stdout=subprocess.PIPE,stderr=subprocess.DEVNULL)
        value=re.search(rb'VmHWM:\s+(\d+)',sample.stdout)
        if value:
            peak=max(peak,int(value[1]))
        time.sleep(1)
    log=proc.communicate()[0].decode('utf-8','replace')
    if 'result=PASS' not in log:
        raise RuntimeError(log[:900])
    rows=[]
    ref='清晨六点第一班列车穿过山谷'*10
    for kind,index,ms,text in re.findall(r'progress=(tts|asr) (\d) (\d+) ms ([^\r\n]+)',log):
        row=dict(kind=kind,warm=int(index),ms=int(ms))
        if kind=='asr':
            row.update(errors=distance(ref,text),reference=len(ref),pcmWavBytes=1920044)
        else:
            row['wavBytes']=int(text.split()[0])
        rows.append(row)
    assert len(rows)==(2 if args.local or args.asr_only else 4)
    print(json.dumps(dict(run=n+1,local=args.local,peakKiB=peak,results=rows)),flush=True)
