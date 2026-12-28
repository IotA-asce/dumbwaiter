"""Serves the app to the phone for one hour, on a private link shown as a QR code (install.png)."""
import os, secrets, socket, subprocess, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__))); PORT = 8821
KEY = secrets.token_urlsafe(12)
u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); u.connect(('192.0.2.1', 9)); IP = u.getsockname()[0]; u.close()
PAGE = '''<!DOCTYPE html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Dumbwaiter</title>
<style>:root{color-scheme:light dark}body{font:18px/1.5 system-ui;max-width:520px;margin:0 auto;padding:28px 20px}a{display:block;text-align:center;background:#1F5C46;color:#fff;font-weight:600;padding:18px;border-radius:12px;text-decoration:none}li{margin:8px 0}</style>
<h1>Dumbwaiter</h1><a href="Dumbwaiter.apk">Download the app</a><ol><li>Open the downloaded file.</li><li>If Android asks, allow your browser to install apps, then go back.</li><li>Tap Install.</li></ol>
<p>Keep this file to yourself. It holds the key that lets a phone send to your Mac.</p></html>'''.encode()
class H(BaseHTTPRequestHandler):
    timeout = 60
    def log_message(self, *a): pass
    def do_GET(self):
        if self.path == f'/{KEY}/': kind, b = 'text/html; charset=utf-8', PAGE
        elif self.path == f'/{KEY}/Dumbwaiter.apk':
            kind, b = 'application/vnd.android.package-archive', open(ROOT + '/app/build/Dumbwaiter.apk', 'rb').read(); print('the phone downloaded the app', flush=True)
        else: return self.send_error(404)
        self.send_response(200); self.send_header('Content-Type', kind); self.send_header('Content-Length', str(len(b))); self.send_header('Cache-Control', 'no-store'); self.end_headers(); self.wfile.write(b)
s = ThreadingHTTPServer((IP, PORT), H)
subprocess.run(['swift', ROOT + '/mac/qr.swift', f'http://{IP}:{PORT}/{KEY}/', ROOT + '/private/install.png'], check=True)
open(ROOT + '/private/install.url', 'w').write(f'http://{IP}:{PORT}/{KEY}/')
threading.Timer(3600, s.shutdown).start(); print('Scan private/install.png with the phone. This page closes in an hour.', flush=True); s.serve_forever(); print('closed after an hour')
