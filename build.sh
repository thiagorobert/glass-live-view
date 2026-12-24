#!/bin/bash
# Build and sign local.glasscam (glasscam.apk) with Google's SDK pieces only:
#   $GLASS_SDK/android.jar (platform API 15) and $GLASS_SDK/d8.jar (lib/d8.jar of the build-tools below)
#   $GLASS_BUILD_TOOLS: aapt2, zipalign, lib/apksigner.jar of build-tools 30.0.3,
#     https://dl.google.com/android/repository/build-tools_r30.0.3-linux.zip
# Output: $GLASS_APP_WORK/out/glasscam.apk. The signing key is made on the first build in $GLASS_APP_WORK/key (mode 600);
# both folders are in .gitignore.
# Keep that key: an update signed with another key can't be installed over the app (uninstall first).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
work=${GLASS_APP_WORK:-$here/work}
sdk=${GLASS_SDK:-$here/sdk}
bt=${GLASS_BUILD_TOOLS:-$sdk/build-tools}
out=$work/out
key=$work/key
umask 077
rm -rf "$out"; mkdir -p "$out/classes" "$out/dex" "$key"; chmod 700 "$key"

if [ ! -e "$key/glasscam.p12" ]; then
  head -c 24 /dev/urandom | base64 | tr -d '/+=\n' > "$key/pass"
  keytool -genkeypair -keystore "$key/glasscam.p12" -storetype PKCS12 -storepass:file "$key/pass" -alias glasscam \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=local.glasscam" 2>/dev/null
fi

javac -Xlint:-options -source 7 -target 7 -bootclasspath "$sdk/android.jar" -d "$out/classes" $(find "$here/src" -name '*.java') 2>&1 \
  | grep -v -E '^Note: |^warning: \[options\]|^[0-9]+ warnings?$' || true
[ -e "$out/classes/local/glasscam/MainActivity.class" ] || { echo "compile failed"; exit 1; }
java -cp "$sdk/d8.jar" com.android.tools.r8.D8 --release --min-api 15 --lib "$sdk/android.jar" --output "$out/dex" \
  $(find "$out/classes" -name '*.class')
"$bt/aapt2" link -o "$out/base.apk" --manifest "$here/AndroidManifest.xml" -I "$sdk/android.jar" \
  --min-sdk-version 15 --target-sdk-version 19
(cd "$out/dex" && zip -q -X "$out/base.apk" classes.dex)
"$bt/zipalign" -f 4 "$out/base.apk" "$out/aligned.apk"
# v1 (JAR) signature: the only kind API 15-23 reads
java -jar "$bt/lib/apksigner.jar" sign --ks "$key/glasscam.p12" --ks-pass "file:$key/pass" --ks-key-alias glasscam \
  --min-sdk-version 15 --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled false \
  --out "$out/glasscam.apk" "$out/aligned.apk"
java -jar "$bt/lib/apksigner.jar" verify --verbose --min-sdk-version 15 --max-sdk-version 19 "$out/glasscam.apk" | grep -E '^Verif|^Verified using v1'
ls -l "$out/glasscam.apk" | awk '{print $5 " bytes"}'
sha256sum "$out/glasscam.apk"
