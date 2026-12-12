#!/usr/bin/env python3
"""EweSticker pack manager: a local web UI that edits the phone's sticker folder over adb.

    python3 tools/sticker_web.py [--port 8765]      # then open http://127.0.0.1:8765

Packs are folders in /sdcard/stickers/. Per pack, `.cover` (image) and `.name` (display name)
are read by the keyboard. Deleted stickers go to /sdcard/.sticker-trash/<pack>/.
After changes the keyboard re-imports via ReloadReceiver (adb shell am broadcast).
Uses $ANDROID_SERIAL like adb itself when several devices are connected.
"""
import argparse
import io
import json
import mimetypes
import os
import re
import shlex
import shutil
import subprocess
import tarfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlparse

REMOTE = "/sdcard/stickers"
TRASH = "/sdcard/.sticker-trash"
RECEIVER = "com.tencent.qqpinyin.ewesticker/com.fredhappyface.ewesticker.ReloadReceiver"
MIRROR = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "sticker-web" / "stickers"
MAX_PACK = 129  # StickerImporter keeps at most this many per pack
MAGIC = {b"GIF8": ".gif", b"\x89PNG": ".png", b"\xff\xd8\xff": ".jpg", b"RIFF": ".webp"}

lock = threading.Lock()  # ponytail: one global lock, edits are rare and fast


class Bad(Exception):
    pass


def adb(*args, data=None):
    r = subprocess.run(["adb", *args], input=data, capture_output=True, timeout=300)
    if r.returncode:
        raise Bad(f"adb {' '.join(args[:2])}: {r.stderr.decode(errors='replace').strip()}")
    return r.stdout


def sh(*cmds):
    """Run shell commands (each a list of words) on the phone, joined with &&."""
    return adb("shell", " && ".join(" ".join(shlex.quote(w) for w in c) for c in cmds)).decode()


def safe(name, pack=False):
    """Validate a file or pack name coming from the browser (trust boundary)."""
    if not isinstance(name, str) or not name or len(name) > 100 or name in (".", ".."):
        raise Bad(f"bad name: {name!r}")
    if re.search(r"[/\\\x00-\x1f]", name) or name.startswith(".") or (pack and name.startswith("__")):
        raise Bad(f"bad name: {name!r}")
    return name


def unique(pack, name):
    d, stem, ext = MIRROR / pack, Path(name).stem, Path(name).suffix
    cand, i = name, 1
    while (d / cand).exists():
        cand, i = f"{stem}-{i}{ext}", i + 1
    return cand


# ---------- mirror ----------

def remote_files():
    out = sh(["find", REMOTE, "-mindepth", "2", "-maxdepth", "2", "-type", "f", "-exec", "stat", "-c", "%s %n", "{}", "+"])
    files = {}
    for line in out.splitlines():
        size, path = line.split(" ", 1)
        files[path[len(REMOTE) + 1:]] = int(size)
    return files


def refresh():
    """Make MIRROR equal to the phone folder, pulling only new/changed files."""
    MIRROR.mkdir(parents=True, exist_ok=True)
    remote = remote_files()
    local = {str(p.relative_to(MIRROR)): p.stat().st_size for p in MIRROR.glob("*/*") if p.is_file()}
    for rel in local.keys() - remote.keys():
        (MIRROR / rel).unlink()
    todo = [rel for rel, size in remote.items() if local.get(rel) != size]
    for i in range(0, len(todo), 100):  # keep the remote command line short
        cmd = "tar -C " + shlex.quote(REMOTE) + " -cf - " + " ".join(shlex.quote(r) for r in todo[i:i + 100])
        with tarfile.open(fileobj=io.BytesIO(adb("exec-out", cmd))) as t:
            t.extractall(MIRROR, filter="data")
    remote_packs = {n for n in sh(["ls", "-1", REMOTE]).splitlines() if n and not n.startswith(".")}
    for d in MIRROR.iterdir():
        if d.is_dir() and d.name not in remote_packs:
            shutil.rmtree(d)
    for name in remote_packs:  # keep empty packs visible
        (MIRROR / name).mkdir(exist_ok=True)
    return len(todo)


def packs():
    res = []
    for d in sorted(p for p in MIRROR.iterdir() if p.is_dir() and not p.name.startswith(".")):
        files = sorted(f.name for f in d.iterdir() if f.is_file() and not f.name.startswith("."))
        name_file, cover = d / ".name", d / ".cover"
        label = name_file.read_text(errors="replace").strip().split("\n")[0] if name_file.exists() else ""
        res.append({"name": d.name, "label": label, "files": files, "max": MAX_PACK,
                    "cover": int(cover.stat().st_mtime) if cover.exists() else 0})
    return res


# ---------- actions (phone first, then mirror) ----------

def move(items, to):
    to = safe(to, pack=True)
    cmds, local = [["mkdir", "-p", f"{REMOTE}/{to}"]], []
    for it in items:
        pack, name = safe(it["pack"], True), safe(it["file"])
        if pack == to or not (MIRROR / pack / name).exists():
            continue
        dest = unique(to, name)
        (MIRROR / to).mkdir(exist_ok=True)
        cmds.append(["mv", f"{REMOTE}/{pack}/{name}", f"{REMOTE}/{to}/{dest}"])
        local.append((MIRROR / pack / name, MIRROR / to / dest))
        (MIRROR / to / dest).touch()  # reserve the name for the next item
    sh(*cmds)
    for src, dst in local:
        src.replace(dst)
    return len(local)


def delete(items):
    cmds, local = [], []
    for it in items:
        pack, name = safe(it["pack"], True), safe(it["file"])
        cmds += [["mkdir", "-p", f"{TRASH}/{pack}"], ["mv", f"{REMOTE}/{pack}/{name}", f"{TRASH}/{pack}/{name}"]]
        local.append(MIRROR / pack / name)
    if cmds:
        sh(*cmds)
    for p in local:
        p.unlink(missing_ok=True)
    return len(local)


def set_cover(pack, name):
    pack, name = safe(pack, True), safe(name)
    sh(["cp", f"{REMOTE}/{pack}/{name}", f"{REMOTE}/{pack}/.cover"])
    shutil.copyfile(MIRROR / pack / name, MIRROR / pack / ".cover")


def set_label(pack, label):
    pack, label = safe(pack, True), str(label).strip()[:20]
    if re.search(r"[\x00-\x1f]", label):
        raise Bad("bad label")
    if label:
        adb("shell", f"printf %s {shlex.quote(label)} > {shlex.quote(f'{REMOTE}/{pack}/.name')}")
        (MIRROR / pack / ".name").write_text(label)
    else:
        sh(["rm", "-f", f"{REMOTE}/{pack}/.name"])
        (MIRROR / pack / ".name").unlink(missing_ok=True)


def new_pack(name):
    name = safe(name, True)
    if (MIRROR / name).exists():
        raise Bad("合集已存在")
    sh(["mkdir", "-p", f"{REMOTE}/{name}"])
    (MIRROR / name).mkdir(parents=True)


def rename_pack(name, to):
    name, to = safe(name, True), safe(to, True)
    if (MIRROR / to).exists():
        raise Bad("目标名已存在")
    sh(["mv", f"{REMOTE}/{name}", f"{REMOTE}/{to}"])
    (MIRROR / name).rename(MIRROR / to)


def delete_pack(name):
    name = safe(name, True)
    if any(not f.name.startswith(".") for f in (MIRROR / name).iterdir()):
        raise Bad("合集不是空的，先把表情移走或删除")
    sh(["rm", "-rf", f"{REMOTE}/{name}"])
    shutil.rmtree(MIRROR / name)


def upload(pack, name, data):
    pack, name = safe(pack, True), safe(Path(name).name)
    ext = next((e for m, e in MAGIC.items() if data.startswith(m)), None)
    if not ext:
        raise Bad(f"{name}: 不是 gif/png/jpg/webp 图片")
    if Path(name).suffix.lower() not in {ext, ".jpeg" if ext == ".jpg" else ext}:
        name = Path(name).stem + ext
    (MIRROR / pack).mkdir(exist_ok=True)
    dest = unique(pack, name)
    tmp = MIRROR.parent / "upload.tmp"
    tmp.write_bytes(data)
    adb("push", str(tmp), f"{REMOTE}/{pack}/{dest}")
    tmp.replace(MIRROR / pack / dest)
    return dest


def reload_keyboard():
    out = adb("shell", "am", "broadcast", "-W", "-n", RECEIVER).decode()
    m = re.search(r'data="(\d+)"', out)
    if not m:
        # ColorOS (Hans) froze the app: the broadcast is queued and runs once the keyboard is opened
        raise Bad("EweSticker 被系统冻结，同步已排队：打开一次表情键盘就会完成（改动已保存在手机上）")
    return int(m.group(1))


ACTIONS = {
    "move": lambda b: move(b["items"], b["to"]),
    "delete": lambda b: delete(b["items"]),
    "cover": lambda b: set_cover(b["pack"], b["file"]),
    "label": lambda b: set_label(b["pack"], b["label"]),
    "new": lambda b: new_pack(b["name"]),
    "rename": lambda b: rename_pack(b["name"], b["to"]),
    "delpack": lambda b: delete_pack(b["name"]),
    "refresh": lambda b: refresh(),
    "reload": lambda b: reload_keyboard(),
}


class Handler(BaseHTTPRequestHandler):
    def send(self, code, body, ctype="application/json; charset=utf-8", extra=()):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for k, v in extra:
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def json(self, obj, code=200):
        self.send(code, json.dumps(obj, ensure_ascii=False).encode())

    def do_GET(self):
        u = urlparse(self.path)
        if u.path == "/":
            return self.send(200, PAGE.encode(), "text/html; charset=utf-8")
        if u.path == "/api/packs":
            with lock:
                return self.json(packs())
        if u.path.startswith("/f/"):
            try:
                pack, name = unquote(u.path[3:]).split("/", 1)
                p = MIRROR / safe(pack, True) / (".cover" if name == ".cover" else safe(name))
                data = p.read_bytes()
            except (ValueError, Bad, OSError):
                return self.send(404, b"not found", "text/plain")
            ctype = mimetypes.guess_type(p.name)[0] or "image/" + (MAGIC.get(data[:4]) or ".gif")[1:]
            return self.send(200, data, ctype, [("Cache-Control", "max-age=86400")])
        self.send(404, b"not found", "text/plain")

    def do_POST(self):
        # localhost only, same-origin only (blocks cross-site requests and DNS rebinding)
        host = self.headers.get("Host", "")
        if not re.fullmatch(r"(127\.0\.0\.1|localhost)(:\d+)?", host) or self.headers.get("Origin") not in (None, f"http://{host}"):
            return self.json({"error": "bad origin"}, 403)
        u = urlparse(self.path)
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        try:
            with lock:
                if u.path == "/api/upload":
                    q = parse_qs(u.query)
                    return self.json({"ok": upload(q["pack"][0], q["name"][0], body)})
                action = ACTIONS.get(u.path.removeprefix("/api/"))
                if not action:
                    return self.json({"error": "unknown action"}, 404)
                return self.json({"ok": action(json.loads(body or b"{}"))})
        except (Bad, KeyError, ValueError, subprocess.TimeoutExpired) as e:
            return self.json({"error": str(e)}, 400)

    def log_message(self, fmt, *args):
        if not self.path.startswith("/f/"):
            super().log_message(fmt, *args)


PAGE = r"""<!doctype html><html lang="zh"><meta charset="utf-8"><title>表情合集管理</title>
<style>
:root{--bg:#1e1f22;--panel:#2b2d31;--fg:#e6e6e6;--mut:#999;--acc:#0fa3a2;--bad:#e5484d}
*{box-sizing:border-box}body{margin:0;font:14px system-ui,sans-serif;background:var(--bg);color:var(--fg);display:flex;height:100vh}
#side{width:250px;background:var(--panel);overflow:auto;padding:8px;flex:none}
.pk{display:flex;align-items:center;gap:8px;padding:6px;border-radius:8px;cursor:pointer;border:2px solid transparent}
.pk:hover{background:#383a40}.pk.on{background:#404249}.pk.drop{border-color:var(--acc)}
.pk img,.pk .ph{width:44px;height:44px;object-fit:contain;border-radius:6px;background:#111;flex:none}
.pk .t{flex:1;min-width:0}.pk .t b{display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.pk small{color:var(--mut)}.pk small.full{color:var(--bad)}
#main{flex:1;display:flex;flex-direction:column;min-width:0}
#bar{display:flex;gap:8px;align-items:center;padding:8px 12px;background:var(--panel);flex-wrap:wrap}
#bar input{width:9em}#bar .sp{flex:1}
button,select,input{font:inherit;color:var(--fg);background:#383a40;border:1px solid #4e5058;border-radius:6px;padding:4px 10px}
button:hover{border-color:var(--acc)}button.acc{background:var(--acc);border-color:var(--acc);color:#fff}button.bad{border-color:var(--bad)}
button:disabled{opacity:.4}
#grid{flex:1;overflow:auto;padding:12px;display:grid;grid-template-columns:repeat(auto-fill,minmax(128px,1fr));gap:10px;align-content:start}
#grid.drop{outline:3px dashed var(--acc);outline-offset:-6px}
.st{position:relative;aspect-ratio:1;background:#111;border-radius:8px;border:3px solid transparent;cursor:pointer;overflow:hidden}
.st img{width:100%;height:100%;object-fit:contain;pointer-events:none}.st.sel{border-color:var(--acc)}
.st .n{position:absolute;bottom:0;left:0;right:0;font-size:11px;background:#000a;padding:1px 4px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;opacity:0}
.st:hover .n{opacity:1}
#status{color:var(--mut)}#status.err{color:var(--bad)}
#hint{color:var(--mut);padding:40px;grid-column:1/-1;text-align:center}
</style>
<div id="side"><button id="newp" style="width:100%;margin-bottom:8px">＋ 新建合集</button><div id="packs"></div></div>
<div id="main">
 <div id="bar">
  <b id="title"></b>显示名 <input id="label" placeholder="同文件夹名">
  <button id="ren">改文件夹名</button><button id="delp" class="bad">删除空合集</button>
  <span class="sp"></span>
  <span id="selinfo"></span>
  <select id="to"></select><button id="mv">移动</button>
  <button id="cover">设为封面</button><button id="del" class="bad">删除</button>
  <button id="up">上传</button><input id="file" type="file" multiple accept="image/*" hidden>
  <span class="sp"></span>
  <span id="status"></span><button id="refresh" title="重新读取手机上的文件夹">刷新</button><button id="sync" class="acc">同步到键盘</button>
 </div>
 <div id="grid"></div>
</div>
<script>
const $=s=>document.querySelector(s);let P=[],cur=null,sel=new Set(),last=null,dirty=false,timer=null;
const esc=s=>s.replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));
const url=(p,f)=>'/f/'+encodeURIComponent(p)+'/'+encodeURIComponent(f);
function status(t,err){const s=$('#status');s.textContent=t;s.className=err?'err':''}
async function api(a,body){const r=await fetch('/api/'+a,{method:'POST',body:JSON.stringify(body||{})});const j=await r.json();if(j.error)throw new Error(j.error);return j.ok}
async function act(a,body,changes=true){try{status('处理中…');const r=await api(a,body);if(changes)touch();await load();return r}catch(e){status(e.message,true);await load()}}
function touch(){dirty=true;status('有改动，稍后自动同步到键盘');clearTimeout(timer);timer=setTimeout(sync,4000)}
async function sync(){clearTimeout(timer);try{status('同步到键盘中…');const n=await api('reload');dirty=false;status('键盘已同步（'+n+' 张）')}catch(e){status(e.message,true)}}
async function load(){P=await (await fetch('/api/packs')).json();if(!P.find(p=>p.name===cur))cur=P[0]?.name??null;for(const k of[...sel])if(!pk()?.files.includes(k))sel.delete(k);render()}
const pk=()=>P.find(p=>p.name===cur);
function render(){
 $('#packs').innerHTML=P.map(p=>{const c=p.cover?url(p.name,'.cover')+'?v='+p.cover:p.files[0]?url(p.name,p.files[0]):'';
  return `<div class="pk${p.name===cur?' on':''}" data-p="${esc(p.name)}">${c?`<img src="${c}">`:'<span class="ph"></span>'}<span class="t"><b>${esc(p.label||p.name)}</b><small class="${p.files.length>p.max?'full':''}">${p.label?esc(p.name)+' · ':''}${p.files.length} 张${p.files.length>p.max?'（超出上限 '+p.max+'）':''}</small></span></div>`}).join('');
 const p=pk();$('#title').textContent=p?p.name:'';$('#label').value=p?.label||'';
 $('#to').innerHTML=P.filter(q=>q.name!==cur).map(q=>`<option value="${esc(q.name)}">${esc(q.label||q.name)}</option>`).join('');
 $('#grid').innerHTML=!p?'<div id="hint">还没有合集</div>':p.files.length?p.files.map(f=>`<div class="st${sel.has(f)?' sel':''}" draggable="true" data-f="${esc(f)}"><img loading="lazy" src="${url(p.name,f)}"><span class="n">${esc(f)}</span></div>`).join(''):'<div id="hint">空合集：把图片文件拖到这里上传，或从别的合集拖表情到左侧</div>';
 const n=sel.size;$('#selinfo').textContent=n?`已选 ${n} 张`:'点选表情（Shift 连选，Ctrl+A 全选）';
 for(const b of['#mv','#del','#to'])$(b).disabled=!n;$('#cover').disabled=n!==1;$('#delp').disabled=!p||p.files.length>0;
}
$('#packs').onclick=e=>{const d=e.target.closest('.pk');if(d){cur=d.dataset.p;sel.clear();last=null;render()}};
$('#grid').onclick=e=>{const d=e.target.closest('.st');if(!d)return;const f=d.dataset.f,fs=pk().files;
 if(e.shiftKey&&last!==null){const[a,b]=[fs.indexOf(last),fs.indexOf(f)].sort((x,y)=>x-y);fs.slice(a,b+1).forEach(x=>sel.add(x))}
 else sel.has(f)?sel.delete(f):sel.add(f);last=f;render()};
const items=()=>[...sel].map(f=>({pack:cur,file:f}));
$('#mv').onclick=()=>act('move',{items:items(),to:$('#to').value});
$('#del').onclick=()=>confirm(`删除 ${sel.size} 张？（会移到手机 /sdcard/.sticker-trash）`)&&act('delete',{items:items()});
$('#cover').onclick=()=>act('cover',{pack:cur,file:[...sel][0]});
$('#label').onchange=e=>act('label',{pack:cur,label:e.target.value});
$('#ren').onclick=async()=>{const to=prompt('新的文件夹名',cur);if(to&&to!==cur){await act('rename',{name:cur,to});cur=to;render()}};
$('#delp').onclick=()=>confirm(`删除空合集 ${cur}？`)&&act('delpack',{name:cur});
$('#newp').onclick=async()=>{const n=prompt('新合集的文件夹名（建议英文/拼音，显示名之后可改成中文）');if(n){await act('new',{name:n});cur=n;render()}};
$('#refresh').onclick=()=>act('refresh',{},false).then(()=>status('已从手机刷新'));
$('#sync').onclick=sync;
document.onkeydown=e=>{if(e.target.tagName==='INPUT')return;
 if(e.key==='a'&&(e.ctrlKey||e.metaKey)&&pk()){e.preventDefault();pk().files.forEach(f=>sel.add(f));render()}
 if(e.key==='Escape'){sel.clear();render()} if(e.key==='Delete'&&sel.size)$('#del').click()};
// drag stickers onto a pack in the sidebar to move them
$('#grid').ondragstart=e=>{const d=e.target.closest('.st');if(!d)return;if(!sel.has(d.dataset.f)){sel.clear();sel.add(d.dataset.f);render()}e.dataTransfer.setData('text/x-stickers','1')};
const side=$('#packs');
side.ondragover=e=>{const d=e.target.closest('.pk');if(d&&e.dataTransfer.types.includes('text/x-stickers')){e.preventDefault();document.querySelectorAll('.pk.drop').forEach(x=>x.classList.remove('drop'));d.classList.add('drop')}};
side.ondragleave=e=>e.target.closest?.('.pk')?.classList.remove('drop');
side.ondrop=e=>{e.preventDefault();const d=e.target.closest('.pk');document.querySelectorAll('.pk.drop').forEach(x=>x.classList.remove('drop'));if(d&&d.dataset.p!==cur)act('move',{items:items(),to:d.dataset.p})};
// drop image files from the desktop / file manager onto the grid to upload
async function uploadFiles(files){if(!cur)return;let ok=0;for(const f of files){status(`上传 ${++ok}/${files.length}…`);
 const r=await fetch('/api/upload?pack='+encodeURIComponent(cur)+'&name='+encodeURIComponent(f.name),{method:'POST',body:f});const j=await r.json();if(j.error){status(j.error,true);ok--}}
 if(ok)touch();await load()}
const grid=$('#grid');
grid.ondragover=e=>{if(e.dataTransfer.types.includes('Files')){e.preventDefault();grid.classList.add('drop')}};
grid.ondragleave=()=>grid.classList.remove('drop');
grid.ondrop=e=>{grid.classList.remove('drop');if(e.dataTransfer.files.length){e.preventDefault();uploadFiles([...e.dataTransfer.files])}};
$('#up').onclick=()=>$('#file').click();$('#file').onchange=e=>{uploadFiles([...e.target.files]);e.target.value=''};
window.onbeforeunload=()=>dirty?'还有改动没同步到键盘':undefined;
load();
</script></html>"""


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--port", type=int, default=8765)
    a = ap.parse_args()
    print("Reading", REMOTE, "from the phone…", flush=True)
    print(f"pulled {refresh()} files into {MIRROR}")
    srv = ThreadingHTTPServer(("127.0.0.1", a.port), Handler)
    print(f"open http://127.0.0.1:{a.port}")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
