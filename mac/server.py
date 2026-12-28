"""Dumbwaiter receiver. Takes files and notes from the paired phone over home Wi-Fi.

POST /batch/<id>/start   {"note", "sentAt" ms, "files": [{"name", "size"}]} -> {"done", "have": [n]}
POST /batch/<id>/file/<n>  the raw bytes of file n
POST /batch/<id>/finish  -> {"done": true}; the folder now appears in inbox/
GET  /hello
Every call carries X-Drop-Token over TLS; the app accepts only this Mac's certificate.
"""
import hmac, json, os, re, shutil, ssl, subprocess, sys, threading, time, unicodedata
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
INBOX = os.environ.get('DROP_INBOX', os.path.join(ROOT, 'inbox'))
PRIVATE = os.environ.get('DROP_PRIVATE', os.path.join(ROOT, 'private'))
PORT = int(os.environ.get('DROP_PORT', '8820'))
PARTIAL = os.path.join(INBOX, '.incoming')
KEEP_FREE, MAX_FILES, MAX_JSON = 3 << 30, 500, 1 << 20
TOKEN = open(os.path.join(PRIVATE, 'token')).read().strip()
lock = threading.Lock()


class Refuse(Exception):
    def __init__(self, code, text): self.code, self.text = code, text


def safe_name(raw, taken):
    name = unicodedata.normalize('NFC', str(raw)).replace('\\', '/').rsplit('/', 1)[-1]
    name = ''.join('_' if unicodedata.category(c)[0] == 'C' or c in ':' else c for c in name).strip().lstrip('.')
    stem, ext = os.path.splitext(name or 'file')
    ext = ext[:20]
    while len((stem + ext).encode()) > 200: stem = stem[:-1]
    pick, i = stem + ext, 1
    while pick.lower() in taken: i += 1; pick = f'{stem}-{i}{ext}'
    taken.add(pick.lower())
    return pick


def finished(batch):
    """The folder a batch already became, if any."""
    for name in sorted(os.listdir(INBOX), reverse=True):
        try:
            with open(os.path.join(INBOX, name, 'send.json')) as f:
                if json.load(f)['id'] == batch: return name
        except (OSError, ValueError, KeyError): pass


def plan_of(batch):
    try:
        with open(os.path.join(PARTIAL, batch, 'send.json')) as f: return json.load(f)
    except OSError: raise Refuse(409, 'Start this send again')


def have(batch, plan):
    out = []
    for i, f in enumerate(plan['files']):
        p = os.path.join(PARTIAL, batch, str(i))
        if os.path.exists(p) and os.path.getsize(p) == f['size']: out.append(i)
    return out


def start(batch, body):
    with lock:
        if finished(batch): return {'done': True, 'have': []}
        try:
            files = [{'name': str(f['name']), 'size': int(f['size'])} for f in body['files']]
            note, sent = str(body.get('note') or ''), int(body['sentAt']) / 1000
        except (KeyError, TypeError, ValueError): raise Refuse(400, 'Not understood')
        if len(files) > MAX_FILES or any(f['size'] < 0 for f in files): raise Refuse(400, f'{MAX_FILES} files at most')
        if not files and not note.strip(): raise Refuse(400, 'Nothing to send')
        now = time.time()
        if not now - 60 * 86400 < sent < now + 600: sent = now
        taken = {'note.txt', 'send.json'}
        for f in files: f['name'] = safe_name(f['name'], taken)
        plan = {'id': batch, 'sent': sent, 'note': note, 'files': files}
        got = have(batch, plan)
        need = sum(f['size'] for i, f in enumerate(files) if i not in got)
        if shutil.disk_usage(INBOX).free - need < KEEP_FREE: raise Refuse(507, 'Your Mac is nearly full')
        d = os.path.join(PARTIAL, batch); os.makedirs(d, exist_ok=True)
        with open(os.path.join(d, 'send.json'), 'w') as f: json.dump(plan, f, ensure_ascii=False, indent=1)
        return {'done': False, 'have': got}


def finish(batch):
    with lock:
        if finished(batch): return {'done': True}
        plan = plan_of(batch); d = os.path.join(PARTIAL, batch)
        if len(have(batch, plan)) != len(plan['files']): raise Refuse(409, 'Some files are missing')
        stamp = datetime.fromtimestamp(plan['sent']).strftime('%Y-%m-%d_%H-%M-%S')
        plan['arrived'] = time.time()
        ready = os.path.join(PARTIAL, batch + '.ready')
        shutil.rmtree(ready, ignore_errors=True); os.mkdir(ready)
        # Hard links keep the numbered copies until the finished folder is in place, so a crash here loses nothing.
        for i, f in enumerate(plan['files']): os.link(os.path.join(d, str(i)), os.path.join(ready, f['name']))
        if plan['note'].strip():
            with open(os.path.join(ready, 'note.txt'), 'w') as f: f.write(plan['note'])
        with open(os.path.join(ready, 'send.json'), 'w') as f: json.dump(plan, f, ensure_ascii=False, indent=1)
        dest, i = os.path.join(INBOX, stamp), 1
        while os.path.exists(dest): i += 1; dest = os.path.join(INBOX, f'{stamp}_{i}')
        os.rename(ready, dest); shutil.rmtree(d, ignore_errors=True)
        print(time.strftime('%F %T'), 'arrived', os.path.basename(dest), len(plan['files']), 'files', flush=True)
        return {'done': True}


class Handler(BaseHTTPRequestHandler):
    protocol_version, timeout = 'HTTP/1.1', 60

    def setup(self):  # the TLS handshake runs in this connection's own thread
        self.request.settimeout(15)
        self.request = context.wrap_socket(self.request, server_side=True)
        super().setup()

    def finish(self):
        super().finish()
        try: self.request.close()
        except OSError: pass

    def log_message(self, *a): pass

    def body(self, n):  # reads at most n bytes and keeps count of what is still coming
        b = self.rfile.read(n); self.left -= len(b); return b

    def reply(self, code, data):
        b = json.dumps(data).encode(); self.close_connection = True
        # Closing with unread bytes resets the connection and the phone never sees the reason.
        spare = 4 << 20
        while self.left > 0 and spare > 0:
            got = len(self.body(min(self.left, 1 << 16)))
            if not got: break
            spare -= got
        self.send_response(code)
        for k, v in (('Content-Type', 'application/json'), ('Content-Length', str(len(b))), ('Connection', 'close')): self.send_header(k, v)
        self.end_headers(); self.wfile.write(b)

    def allowed(self):
        if hmac.compare_digest(self.headers.get('X-Drop-Token', '').encode(), TOKEN.encode()): return True
        self.reply(403, {'error': 'This phone is not paired'})

    def do_GET(self):
        self.left = 0
        if self.allowed(): self.reply(200, {'ok': True}) if self.path == '/hello' else self.reply(404, {'error': 'Not found'})

    def do_POST(self):
        size = self.headers.get('Content-Length', '')
        self.left = n = int(size) if re.fullmatch(r'[0-9]{1,15}', size) else 0
        if not self.allowed(): return
        try:
            m = re.fullmatch(r'/batch/([0-9a-f]{32})/(start|finish|file/(\d{1,3}))', self.path)
            if not m: raise Refuse(404, 'Not found')
            if not size: raise Refuse(411, 'No size given')
            if m[3] is not None: out = self.take(m[1], int(m[3]), n)
            else:
                if n > MAX_JSON: raise Refuse(413, 'Note too long')
                raw = self.body(n)
                if m[2] == 'finish': out = finish(m[1])
                else:
                    try: body = json.loads(raw)
                    except ValueError: raise Refuse(400, 'Not understood')
                    out = start(m[1], body)
            self.reply(200, out)
        except Refuse as r: self.reply(r.code, {'error': r.text})

    def take(self, batch, i, n):
        plan = plan_of(batch)
        if i >= len(plan['files']) or n != plan['files'][i]['size']: raise Refuse(409, 'The file changed, start again')
        part = os.path.join(PARTIAL, batch, f'.{os.urandom(6).hex()}')
        try:
            with open(part, 'xb') as f:
                left = n
                while left:
                    b = self.body(min(left, 1 << 20))
                    if not b: raise ConnectionError('cut off')
                    f.write(b); left -= len(b)
            os.replace(part, os.path.join(PARTIAL, batch, str(i)))
        finally:
            if os.path.exists(part): os.remove(part)
        return {'saved': i}


class Server(ThreadingHTTPServer):
    daemon_threads = True
    def handle_error(self, request, client):
        e = sys.exc_info()[1]
        if not isinstance(e, (OSError, ssl.SSLError)): super().handle_error(request, client)


def announce():  # lets the app find this Mac whatever its address is
    while True:
        p = subprocess.Popen(['/usr/bin/dns-sd', '-R', 'Phone Drop', '_phonedrop._tcp', 'local', str(PORT)],
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        p.wait(); time.sleep(10)


def tidy():  # half-finished sends the phone gave up on
    while True:
        for n in os.listdir(PARTIAL):
            p = os.path.join(PARTIAL, n)
            if time.time() - os.path.getmtime(p) > 14 * 86400: shutil.rmtree(p, ignore_errors=True)
        time.sleep(86400)


if __name__ == '__main__':
    os.umask(0o077); os.makedirs(PARTIAL, exist_ok=True)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(os.path.join(PRIVATE, 'mac.pem'), os.path.join(PRIVATE, 'mac.key'))
    server = Server(('0.0.0.0', PORT), Handler)
    if not os.environ.get('DROP_QUIET'): threading.Thread(target=announce, daemon=True).start()
    threading.Thread(target=tidy, daemon=True).start()
    print(time.strftime('%F %T'), 'ready on', PORT, flush=True)
    server.serve_forever()
