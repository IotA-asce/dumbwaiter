#!/bin/zsh
# Sets up this Mac: makes the pairing keys, builds the app, and keeps the receiver running from login.
# ./setup.sh               everything
# ./setup.sh --no-service  keys and app only
# Safe to run again. It never replaces existing keys.
set -euo pipefail
cd "${0:A:h}"; ROOT=$PWD; LABEL=com.iota.phone-drop
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Library/Android/sdk}
fail() { echo "$1" >&2; exit 1 }
command -v python3 >/dev/null || fail "Python 3 is missing. Run: xcode-select --install"
command -v swift >/dev/null || fail "Swift is missing. Run: xcode-select --install"
java -version >/dev/null 2>&1 || fail "A Java JDK, 17 or newer, is missing."
[ -x $ANDROID_HOME/build-tools/36.1.0/aapt2 ] && [ -f $ANDROID_HOME/platforms/android-36/android.jar ] || fail "Android build tools not found in $ANDROID_HOME. The README says how to get them."

mkdir -p private inbox; chmod 700 private inbox; umask 077
[ -f private/token ] || openssl rand -hex 32 > private/token
if [ ! -f private/mac.pem ]; then
  /usr/bin/openssl ecparam -name prime256v1 -genkey -noout -out private/mac.key
  /usr/bin/openssl req -new -x509 -key private/mac.key -sha256 -days 9000 -subj "/CN=Phone Drop" -out private/mac.pem
fi
./app/build.sh 2>/dev/null || { echo "The build failed. Here it is again with the details:" >&2; ./app/build.sh; }

if [ "${1:-}" != --no-service ]; then
  P=$HOME/Library/LaunchAgents/$LABEL.plist; mkdir -p ${P:h} $HOME/Library/Logs
  python3 - $P $LABEL "$(command -v python3)" $ROOT/mac/server.py $HOME/Library/Logs/phone-drop.log <<'PY'
import plistlib, sys
path, label, python, server, log = sys.argv[1:]
with open(path, 'wb') as f:
    plistlib.dump({'Label': label, 'ProgramArguments': [python, '-B', server], 'RunAtLoad': True, 'KeepAlive': True,
                   'ThrottleInterval': 30, 'StandardOutPath': log, 'StandardErrorPath': log}, f)
PY
  launchctl bootout gui/$UID/$LABEL 2>/dev/null || true
  for i in {1..10}; do launchctl bootstrap gui/$UID $P 2>/dev/null && break; sleep 1; done
  for i in {1..10}; do nc -z 127.0.0.1 8820 2>/dev/null && break; sleep 1; done
  nc -z 127.0.0.1 8820 2>/dev/null || fail "The receiver did not start. Look in ~/Library/Logs/phone-drop.log"
  echo "The receiver is running and will start at login."
fi
echo "Next: python3 mac/install_page.py, then scan private/install.png with the phone."
