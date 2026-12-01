#!/usr/bin/env bash
set -euo pipefail
project_root="$(cd "$(dirname "$0")/.." && pwd)"
if [[ -z "${JAVA_HOME:-}" && -d "/Applications/Android Studio.app/Contents/jbr/Contents/Home" ]]; then
  export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
fi
if [[ -z "${ANDROID_HOME:-}" && -d "$HOME/Library/Android/sdk" ]]; then
  export ANDROID_HOME="$HOME/Library/Android/sdk"
fi
"$project_root/android/gradlew" -p "$project_root/android" "$@" :app:assemblePreview
mkdir -p "$project_root/dist/Android"
cp "$project_root/android/app/build/outputs/apk/preview/app-preview.apk" "$project_root/dist/Android/PaperDesk-0.2.0-Android-preview.apk"
python3 - "$project_root/dist/Android" <<'PY'
import hashlib
import pathlib
import sys
directory = pathlib.Path(sys.argv[1])
apk = directory / 'PaperDesk-0.2.0-Android-preview.apk'
(directory / 'SHA256SUMS.txt').write_text(hashlib.sha256(apk.read_bytes()).hexdigest() + '  ' + apk.name + '\n')
print('Android preview APK:', apk)
PY
