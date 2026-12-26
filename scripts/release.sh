#!/usr/bin/env bash
# Publica en GitHub la versión indicada por appVersion en app/build.gradle.kts.
# Uso: scripts/release.sh "Notas que verá el usuario al actualizar"
set -euo pipefail
cd "$(dirname "$0")/.."
export PATH="$JAVA_HOME/bin:$PATH" # apksigner busca java en el PATH

notes=${1:?Faltan las notas de la versión}
version=$(sed -nE 's/^val appVersion = .*getOrElse\("([0-9.]+)"\)$/\1/p' app/build.gradle.kts)
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "No se pudo leer appVersion"; exit 1; }
[[ -z $(git status --porcelain) ]] || { echo "Hay cambios sin commit"; exit 1; }
[[ $(git branch --show-current) == main ]] || { echo "Publica desde main"; exit 1; }
[[ -z $(git tag -l "v$version") ]] || { echo "v$version ya existe: sube appVersion"; exit 1; }

./gradlew testDebugUnitTest lintDebug assembleRelease
apk="app/build/outputs/apk/release/office-viewer-$version.apk"
cp app/build/outputs/apk/release/app-release.apk "$apk"
"$ANDROID_HOME/build-tools/37.0.0/apksigner" verify "$apk"

git tag -a "v$version" -m "v$version"
git push origin main "v$version"
gh release create "v$version" "$apk" --title "v$version" --notes "$notes"
