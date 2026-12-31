"""Alternate cold starts of two portable packages and compare startup, memory and CPU."""
import json, os, re, statistics, subprocess, sys, tempfile, time, zipfile
from pathlib import Path
sys.path.insert(0, 'scripts')
import desktop_smoke as smoke
RUNS = int(sys.argv[1]); packages = {'base': sys.argv[2], 'change': sys.argv[3]}
SETTLE = 25
root = Path(tempfile.mkdtemp(prefix='bench-')); results = {k: [] for k in packages}; exes = {}
for name, package in packages.items():
    with zipfile.ZipFile(package) as archive: archive.extractall(root / name)
    exes[name] = str(root / name / 'Mulic.exe')
def sample(exe):
    script = f"$p=@(Get-Process Mulic -ErrorAction SilentlyContinue | ? {{$_.Path -eq '{exe}'}} | sort WorkingSet64)[-1]; if($p){{ @{{ws=$p.WorkingSet64;priv=$p.PrivateMemorySize64;cpu=$p.TotalProcessorTime.TotalSeconds}} | ConvertTo-Json -Compress }}"
    return json.loads(subprocess.run(smoke.powershell(script), capture_output=True, text=True, timeout=30).stdout.strip() or '{}')
def run(name, index, record=True):
    work = root / f'{name}-{index}'; work.mkdir(); profile = work / 'profile'
    env = smoke.profile_environment(profile); env['METROLIST_STARTUP_TRACE'] = '1'
    # One CDS cache per variant, so the runs after the first use its own archive.
    env['LOCALAPPDATA'] = str(root / f'{name}-local'); Path(env['LOCALAPPDATA']).mkdir(exist_ok=True)
    log = profile / 'state/metrolist/logs/app.log'
    with (work / 'out.log').open('wb') as out:
        process = subprocess.Popen([exes[name]], cwd=work, env=env, stdout=out, stderr=subprocess.STDOUT)
        text = ''; end = time.monotonic() + 60
        while time.monotonic() < end:
            text = (log.read_text('utf-8', 'replace') if log.exists() else '') + (work / 'out.log').read_text('utf-8', 'replace')
            if 'stage=app-frame' in text: break
            time.sleep(.2)
        time.sleep(SETTLE); usage = sample(exes[name])
        try: smoke.quit_app(process, exes[name], 'win32')
        except Exception as error: print(name, index, 'quit:', error)
    stages = {m[1]: int(m[2]) for m in re.finditer(r'stage=(\S+) .*?uptimeMs=(\d+)', text)}
    row = {**stages, **{'ws_mb': usage.get('ws', 0) / 2**20, 'private_mb': usage.get('priv', 0) / 2**20, 'cpu_s': usage.get('cpu', 0)}}
    print(name, index, json.dumps(row), flush=True)
    if record: results[name].append(row)
    time.sleep(1)
for name in packages: run(name, 'warm', record=False)
for index in range(RUNS):
    for name in (packages if index % 2 == 0 else reversed(list(packages))): run(name, index)
print('\nmetric | base median (min-max) | change median (min-max)')
for key in results['base'][0]:
    def show(name):
        v = [r[key] for r in results[name] if key in r]
        return f'{statistics.median(v):.0f} ({min(v):.0f}-{max(v):.0f})' if v else '-'
    print(key, '|', show('base'), '|', show('change'))
