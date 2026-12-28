"""Runs the receiver on a spare port with throwaway keys and folders, and checks its contract."""
import http.client, json, os, socket, ssl, subprocess, sys, tempfile, time, unittest, uuid
HERE = os.path.dirname(os.path.abspath(__file__)); PORT = 18820

class T(unittest.TestCase):
    @classmethod
    def setUpClass(c):
        c.tmp = tempfile.TemporaryDirectory(); c.priv, c.box = c.tmp.name + '/p', c.tmp.name + '/in'; os.mkdir(c.priv); os.mkdir(c.box)
        open(c.priv + '/token', 'w').write('t' * 64)
        subprocess.run(['/usr/bin/openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '2', '-subj', '/CN=t', '-keyout', c.priv + '/mac.key', '-out', c.priv + '/mac.pem'], check=True, capture_output=True)
        c.env = dict(os.environ, DROP_INBOX=c.box, DROP_PRIVATE=c.priv, DROP_PORT=str(PORT), DROP_QUIET='1')
        c.p = subprocess.Popen([sys.executable, HERE + '/server.py'], env=c.env, stdout=subprocess.DEVNULL)
        c.ctx = ssl._create_unverified_context()  # the app's own certificate check is tested in app/test
        for _ in range(50):
            try: socket.create_connection(('127.0.0.1', PORT)).close(); break
            except OSError: time.sleep(.1)
    @classmethod
    def tearDownClass(c): c.p.terminate(); c.p.wait(); c.tmp.cleanup()

    def call(self, path, body=b'', token='t' * 64, method='POST'):
        h = http.client.HTTPSConnection('127.0.0.1', PORT, context=self.ctx, timeout=10)
        h.request(method, path, body if isinstance(body, bytes) else json.dumps(body).encode(), {'X-Drop-Token': token})
        r = h.getresponse(); return r.status, json.loads(r.read())
    def begin(self, files, note='', sent=None, b=None):
        b = b or uuid.uuid4().hex
        return b, self.call(f'/batch/{b}/start', {'note': note, 'sentAt': int((sent or time.time()) * 1000), 'files': [{'name': n, 'size': len(d)} for n, d in files]})
    def send(self, files, note='', sent=None):
        b, r = self.begin(files, note, sent); self.assertEqual(r[0], 200, r)
        for i, (_, d) in enumerate(files): self.assertEqual(self.call(f'/batch/{b}/file/{i}', d)[0], 200)
        self.assertEqual(self.call(f'/batch/{b}/finish')[0], 200); return b
    def folder(self, b):
        hit = [n for n in os.listdir(self.box) if n[0] != '.' and json.load(open(f'{self.box}/{n}/send.json'))['id'] == b]
        self.assertEqual(len(hit), 1); return f'{self.box}/{hit[0]}'

    def test_files_and_note(self):
        big = os.urandom(3_000_000); b = self.send([('a photo.jpg', big), ('বাংলা.pdf', b'x'), ('empty.txt', b'')], 'use this\nplease')
        d = self.folder(b)
        self.assertEqual(open(d + '/a photo.jpg', 'rb').read(), big)
        self.assertEqual(sorted(os.listdir(d)), sorted(['a photo.jpg', 'বাংলা.pdf', 'empty.txt', 'note.txt', 'send.json']))
        out = subprocess.run([sys.executable, HERE + '/drop.py', 'list'], env=self.env, capture_output=True, text=True).stdout
        self.assertIn('use this', out); self.assertIn(d + '/a photo.jpg', out)
    def test_note_only(self): self.assertEqual(open(self.folder(self.send([], 'hi')) + '/note.txt').read(), 'hi')
    def test_bad_names(self):
        d = self.folder(self.send([('../../evil', b'1'), ('evil', b'2'), ('note.txt', b'3'), ('.zshrc', b'4'), ('x' * 400 + '.png', b'5'), ('a\nb.txt', b'6'), ('', b'7'), ('..', b'8')], 'n'))
        self.assertEqual(open(d + '/note.txt').read(), 'n'); self.assertEqual(len(os.listdir(d)), 10)
        self.assertEqual(open(d + '/note-2.txt').read(), '3'); self.assertTrue({'evil', 'evil-2', 'zshrc', 'a_b.txt', 'file'} <= set(os.listdir(d)))
    def test_same_second(self):
        t = time.time() - 5000; a, b = self.send([('a', b'1')], sent=t), self.send([('a', b'2')], sent=t); self.assertNotEqual(self.folder(a), self.folder(b))
    def test_retry_makes_no_copy(self):
        b = self.send([('a', b'1')]); self.assertEqual(self.call(f'/batch/{b}/finish')[1], {'done': True})
        self.assertTrue(self.begin([('a', b'1')], b=b)[1][1]['done']); self.folder(b)
    def test_resume_after_cut(self):
        f = [('a', b'one'), ('b', b'z' * 500000)]; b, _ = self.begin(f); self.call(f'/batch/{b}/file/0', b'one')
        s = self.ctx.wrap_socket(socket.create_connection(('127.0.0.1', PORT)))
        s.sendall(f'POST /batch/{b}/file/1 HTTP/1.1\r\nX-Drop-Token: {"t"*64}\r\nContent-Length: 500000\r\n\r\n'.encode() + b'z' * 1000); s.close(); time.sleep(.3)
        self.assertEqual(self.call(f'/batch/{b}/finish')[0], 409)
        self.assertEqual(self.begin(f, b=b)[1][1], {'done': False, 'have': [0]})
        self.call(f'/batch/{b}/file/1', f[1][1]); self.assertEqual(self.call(f'/batch/{b}/finish')[0], 200); self.folder(b)
    def test_refusals(self):
        self.assertEqual(self.call('/hello', method='GET')[0], 200); self.assertEqual(self.call('/hello', token='no', method='GET')[0], 403)
        self.assertEqual(self.call('/batch/' + 'a' * 32 + '/start', {}, token='')[0], 403)
        self.assertEqual(self.call('/batch/../../x/start', {})[0], 404); self.assertEqual(self.begin([])[1][0], 400)
        b, _ = self.begin([('a', b'123')]); self.assertEqual(self.call(f'/batch/{b}/file/0', b'1234')[0], 409); self.assertEqual(self.call(f'/batch/{b}/file/7', b'123')[0], 409)
        h = uuid.uuid4().hex; self.assertEqual(self.call(f'/batch/{h}/start', {'note': '', 'sentAt': int(time.time() * 1000), 'files': [{'name': 'a', 'size': 1 << 50}]})[0], 507)
    def test_idle_client_does_not_block_others(self):
        s = socket.create_connection(('127.0.0.1', PORT)); t = time.time(); self.assertEqual(self.call('/hello', method='GET')[0], 200); self.assertLess(time.time() - t, 2); s.close()

if __name__ == '__main__': unittest.main()
