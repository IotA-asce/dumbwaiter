#!/bin/zsh
# Runs the app's own sending code on the Mac against two throwaway receivers, one of them an impostor.
set -euo pipefail
cd "${0:A:h}/.."; W=$(mktemp -d); J=build/test-json.jar; mkdir -p build
trap 'kill $A $B 2>/dev/null; rm -rf $W' EXIT
[ -f $J ] || curl -fsS -o $J https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar
for n in real fake; do mkdir -p $W/$n/p $W/$n/in; echo same-token > $W/$n/p/token
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 2 -subj "/CN=Phone Drop" -keyout $W/$n/p/mac.key -out $W/$n/p/mac.pem 2>/dev/null; done
DROP_QUIET=1 DROP_PORT=18831 DROP_INBOX=$W/real/in DROP_PRIVATE=$W/real/p python3 ../mac/server.py >/dev/null & A=$!
DROP_QUIET=1 DROP_PORT=18832 DROP_INBOX=$W/fake/in DROP_PRIVATE=$W/fake/p python3 ../mac/server.py >/dev/null & B=$!
javac -nowarn -d $W/c -cp $J src/com/iota/phonedrop/{Sender,Outbox}.java test/ClientTest.java; sleep 1
java -cp $W/c:$J com.iota.phonedrop.ClientTest 18831 $W/real/p 18832 $W/real/in
[ -z "$(ls $W/fake/in)" ] && [ -z "$(ls -A $W/fake/in/.incoming)" ] && echo "ok  the impostor holds nothing"
