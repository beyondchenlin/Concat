# SPDX-License-Identifier: AGPL-3.0-or-later
"""Run only with BKCutM0, BKCutM0Relay and the dedicated Loopback host."""
import argparse
import pathlib
import re
import subprocess
import time
from queue import Queue, Empty
from threading import Thread

parser=argparse.ArgumentParser()
parser.add_argument('workspace',type=pathlib.Path)
parser.add_argument('--host',type=pathlib.Path)
args=parser.parse_args()
work=args.workspace.resolve()
root=work/'bkcut-sync-test-data'
assert (root/'.bkcut-sync-test').read_text().strip()=='BK CUT isolated sync data v1'
pkg='com.beyondchenlin.bkcut.synctest'
phone,relay='emulator-5588','emulator-5590'

def adb(serial,*cmd):
    return subprocess.check_output(['adb','-s',serial,*cmd],timeout=20).decode('utf-8','replace').strip()

def ip(serial):
    return re.search(r'inet (10\.0\.2\.\d+)/',adb(serial,'shell','ip','-4','addr','show','wlan0'))[1]

assert adb(phone,'emu','avd','name').splitlines()[0]=='BKCutM0'
assert adb(relay,'emu','avd','name').splitlines()[0]=='BKCutM0Relay'
assert adb(phone,'shell','getprop','sys.boot_completed')=='1'
assert 'enabled' in adb(phone,'shell','cmd','wifi','status').splitlines()[0]
prior_data=adb(phone,'shell','settings','get','global','mobile_data')
mobile='disable' if prior_data=='0' else 'enable'
probe=subprocess.Popen(['adb','-s',phone,'shell','am','instrument','-w','-e','phase','qa-reconnect',
                        pkg+'/app.concat.editor.generation.Probe'],stdout=subprocess.PIPE)
lines=Queue()
def read():
    for line in probe.stdout:
        lines.put(line.decode('utf-8','replace').strip())
    lines.put(None)
Thread(target=read,daemon=True).start()
host=None
ok=False
start=time.monotonic()
try:
    while True:
        line=lines.get(timeout=195)
        if line is None:
            break
        if 'progress=' in line or 'failure=' in line or 'result=' in line:
            print(round(time.monotonic()-start,2),line,flush=True)
        if 'progress=OFFLINE' in line:
            host=subprocess.Popen([str(args.host or work/'testhost/Loopback.exe'),str(root),str(work/'package/concat.exe')],
                                  creationflags=subprocess.CREATE_NO_WINDOW)
        if 'progress=ADMITTED' in line:
            adb(phone,'shell','svc','data','disable')
            adb(phone,'shell','svc','wifi','disable')
        if 'progress=WAITING' in line:
            time.sleep(2)
            adb(phone,'shell','svc','wifi','enable')
        if 'progress=RECOVERED' in line:
            adb(relay,'shell','am','instrument','-e','repeat','yes','-e','host',ip(relay),'-e','peer',ip(phone),
                '-e','service','BKCutTest-518ec012','-e','port','17421','app.bkcut.m0/.Relay')
        ok=ok or 'result=PASS' in line
finally:
    adb(phone,'shell','svc','wifi','enable')
    adb(phone,'shell','svc','data',mobile)
    adb(relay,'shell','am','force-stop','app.bkcut.m0')
    if probe.poll() is None:
        adb(phone,'shell','am','force-stop',pkg)
    if host and host.poll() is None:
        (root/'action').write_text('stop')
        host.wait(timeout=90)
assert ok
