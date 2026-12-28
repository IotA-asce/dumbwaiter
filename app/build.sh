#!/bin/zsh
# Builds and signs the app with Google's command-line tools. No Gradle. Output: build/Dumbwaiter.apk
set -euo pipefail
cd "${0:A:h}"
for f in token mac.pem; do [ -f ../private/$f ] || { echo "Run ./setup.sh first"; exit 1; }; done
SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}; T=$SDK/build-tools/36.1.0; JAR=$SDK/platforms/android-36/android.jar; P=../private; B=build
CODE=1$(date +%y%j%H%M); WIFI=$(route -n get default | awk '/interface/{print $2}')
rm -rf $B; mkdir -p $B/{assets,classes,gen,dex}
[ -f $P/signing.pass ] || (umask 077; openssl rand -hex 24 > $P/signing.pass)
[ -f $P/signing.p12 ] || (umask 077; keytool -genkeypair -keystore $P/signing.p12 -storetype PKCS12 -storepass:file $P/signing.pass -alias drop -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Phone Drop")
cp $P/token $P/mac.pem $B/assets/; echo "$(ipconfig getifaddr $WIFI) ${DROP_PORT:-8820}" > $B/assets/address
$T/aapt2 compile --dir res -o $B/res.zip
$T/aapt2 link -I $JAR --manifest AndroidManifest.xml -A $B/assets --min-sdk-version 34 --target-sdk-version 36 --version-code $CODE --version-name $(date +%Y.%m.%d) --java $B/gen -o $B/raw.apk $B/res.zip
javac -nowarn --release 17 -Xlint:-options -cp $JAR -d $B/classes src/com/iota/phonedrop/*.java $B/gen/com/iota/phonedrop/R.java
$T/d8 --release --min-api 34 --lib $JAR --output $B/dex $B/classes/com/iota/phonedrop/*.class
(cd $B/dex && zip -q ../raw.apk classes.dex)
$T/zipalign -f 4 $B/raw.apk $B/aligned.apk
$T/apksigner sign --ks $P/signing.p12 --ks-type PKCS12 --ks-pass file:$P/signing.pass --out $B/Dumbwaiter.apk $B/aligned.apk
$T/apksigner verify --print-certs $B/Dumbwaiter.apk | head -1
rm -f $B/raw.apk $B/aligned.apk; chmod 600 $B/Dumbwaiter.apk; ls -l $B/Dumbwaiter.apk
