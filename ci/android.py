"""Проверка на эмуляторе: языки, буквенный код, выключение после 3 неверных кодов. Аргумент: phone или tv."""
import subprocess, sys, time, re, os, urllib.request, urllib.error
tv = sys.argv[1] == 'tv'; pkg = 'app.nasphotosync' + ('.tv' if tv else '')
os.makedirs('shots', exist_ok=True)
def sh(*a): return subprocess.run(['adb', *a], capture_output=True, text=True, timeout=60)
def shell(c): return sh('shell', c).stdout
def shot(n):
    with open(f'shots/{sys.argv[1]}-{n}.png', 'wb') as f: f.write(subprocess.run(['adb', 'exec-out', 'screencap', '-p'], capture_output=True).stdout)
def ui():
    for _ in range(4):
        shell('uiautomator dump /sdcard/u.xml'); x = shell('cat /sdcard/u.xml')
        if '<hierarchy' in x: return x
        time.sleep(2)
    return ''
def tap(rid):
    m = re.search(r'resource-id="[^"]*:id/%s"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"' % rid, ui())
    if not m: print('NO VIEW', rid); return False
    a = list(map(int, m.groups())); shell(f'input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}'); time.sleep(3); return True
def text(rid):
    x = ui(); m = re.search(r'text="([^"]*)" resource-id="[^"]*:id/%s"' % rid, x); return m and m[1]
def req(port, code, path='/check'):
    r = urllib.request.Request(f'http://127.0.0.1:{port}{path}', headers={'X-Token': code} if code else {})
    try: return urllib.request.urlopen(r, timeout=8).status
    except urllib.error.HTTPError as e: return e.code
    except Exception as e: return type(e).__name__
def start(act): shell(f'am start -n {pkg}/app.nasphotosync.{act}'); time.sleep(6)
def lang(l):
    shell(f'am force-stop {pkg}')
    xml = f'<?xml version="1.0" encoding="utf-8" standalone="yes" ?><map><string name="code">{l}</string></map>'
    subprocess.run(['adb', 'shell', f"run-as {pkg} sh -c 'mkdir -p shared_prefs; cat > shared_prefs/lang.xml'"], input=xml, text=True)
sh('forward', 'tcp:8766', 'tcp:8766'); sh('forward', 'tcp:8765', 'tcp:8765')
for p in ('READ_EXTERNAL_STORAGE', 'ACCESS_MEDIA_LOCATION'): shell(f'pm grant {pkg} android.permission.{p}')
main = 'TvActivity' if tv else 'MainActivity'
for l in ('es', 'fr', 'it', 'zh', 'en', 'ru'):
    lang(l); start(main); shot(f'main-{l}')
shell('dumpsys activity activities | grep -i resumed')
if tv:
    print('lang button', tap('btnLang')); shot('langs'); shell('input keyevent 4'); time.sleep(1)
    prefix = 'tv'
else:
    tap('btnSettings'); shell('input swipe 300 1500 300 100'); shell('input swipe 300 1500 300 100'); time.sleep(1); shot('settings')
    print('lang row', tap('rowLang')); shot('langs')
    m = re.search(r'text="Italiano"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', ui())
    if m: a = list(map(int, m.groups())); shell(f'input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}'); time.sleep(4); shot('after-italian'); shell('input keyevent 4'); time.sleep(4); shot('main-after-italian')
    lang('ru'); start(main)
    tap('btnReceive')
time.sleep(3); shot('receive')
code = (text('tvCode') or '').replace(' ', ''); print('code', code, bool(re.fullmatch(r'[a-z0-9]{6}', code)))
print('good code', req(8766, code), 'upper', req(8766, code.upper()))
print('bad codes', req(8766, 'aaaaaa'), req(8766, 'bbbbbb'), req(8766, 'cccccc'))
time.sleep(4); shot('blocked'); print('after block', req(8766, code)); print('status', text('tvStatus'), '|', text('tvHint' if tv else 'tvAuto'))
if not tv: shell('cmd statusbar expand-notifications'); time.sleep(2); shot('notification'); shell('cmd statusbar collapse'); time.sleep(1)
if not tv:
    shell('input keyevent 4'); time.sleep(2); tap('btnReceive'); print('reopened screen stays off:', req(8766, code))
tap('btnToggle'); time.sleep(3); shot('reenabled')
new = (text('tvCode') or '').replace(' ', ''); print('new code differs', new != code, 'old', [req(8766, code) for _ in range(4)], 'new', req(8766, new))
if not tv:
    shell(f'am force-stop {pkg}')
    subprocess.run(['adb', 'shell', f"run-as {pkg} ls shared_prefs"])
    start(main); tap('btnSettings'); tap('rbSource'); shell('input keyevent 4'); time.sleep(3); tap('btnServe'); shot('source')
    pw = (text('tvPassword') or '').replace(' ', ''); print('source', pw, req(8765, pw, '/ping'), req(8765, 'x1', '/ping'), req(8765, 'x2', '/ping'), req(8765, 'x3', '/ping'))
    time.sleep(4); shot('source-blocked'); print('source after', req(8765, pw, '/ping'), text('tvServeSub'))
if not tv:
    # «Старая» версия находит на GitHub новую, скачивает её и открывает установку
    print('old', sh('install', '-r', '-d', 'old/app.apk').stdout.strip())
    shell(f'run-as {pkg} rm -f shared_prefs/updater.xml'); start(main); shot('upd1-banner'); print('banner:', text('tvUpdate'))
    tap('tvUpdate'); shot('upd2-loading'); time.sleep(20); shot('upd3-permission'); print('top:', re.findall(r'package="([^"]+)"', ui())[:1])
    tap('switchWidget') or tap('switch_widget'); time.sleep(3); print('after allow:', re.findall(r'package="([^"]+)"', ui())[:1]); shot('upd3b-allowed'); start(main); shot('upd4-installer'); print('top:', re.findall(r'package="([^"]+)"', ui())[:1])
if not tv:
    print('installer text:', re.findall(r'text="([^"]+)"', ui())[:6])
print('CRASHES', sh('logcat', '-d', '-b', 'crash').stdout[-3000:])
