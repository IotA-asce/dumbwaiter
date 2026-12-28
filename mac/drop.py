"""What the phone sent. Usage: drop.py [latest | list [how many]]"""
import json, os, sys, time
INBOX = os.environ.get('DROP_INBOX', os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), 'inbox'))

def sends():
    for n in sorted((n for n in os.listdir(INBOX) if n[0] != '.'), reverse=True):
        try:
            with open(os.path.join(INBOX, n, 'send.json')) as f: yield n, json.load(f)
        except (OSError, ValueError): pass

when = lambda t: time.strftime('%a %d %b %Y, %H:%M', time.localtime(t))
what = sys.argv[1] if len(sys.argv) > 1 else 'latest'
if what not in ('latest', 'list'): sys.exit(__doc__)
count = 1 if what == 'latest' else int(sys.argv[2]) if len(sys.argv) > 2 else 10
shown = 0
for n, s in sends():
    if shown == count: break
    shown += 1
    late = f' (arrived {when(s["arrived"])})' if s['arrived'] - s['sent'] > 120 else ''
    print(f'Sent {when(s["sent"])}{late}')
    if s['note'].strip(): print('Note: ' + s['note'].strip())
    for f in s['files']: print('  ' + os.path.join(INBOX, n, f['name']))
if not shown: print('Nothing has arrived yet.')
partial = os.path.join(INBOX, '.incoming')
busy = [n for n in (os.listdir(partial) if os.path.isdir(partial) else []) if time.time() - os.path.getmtime(os.path.join(partial, n)) < 600]
if busy: print('Another send is still arriving. Look again in a moment.')
