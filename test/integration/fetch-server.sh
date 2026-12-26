#!/usr/bin/env bash
# Kullanım: fetch-server.sh <paper|purpur|spigot> <sürüm> <hedef.jar>
set -euo pipefail
platform=$1; version=$2; out=$3
UA="ItemLog-CI (https://github.com/jesthub25/ItemLog)"
get() { curl -fsSL --retry 4 --retry-delay 5 -A "$UA" "$@"; }
[ -s "$out" ] && { echo "önbellekten: $out"; exit 0; }
mkdir -p "$(dirname "$out")"
case "$platform" in
  paper)
    url=$(get "https://fill.papermc.io/v3/projects/paper/versions/$version/builds/latest" | jq -r '.downloads["server:default"].url')
    get "$url" -o "$out" ;;
  purpur)
    get "https://api.purpurmc.org/v2/purpur/$version/latest/download" -o "$out" ;;
  spigot)
    work=$(mktemp -d); cd "$work"
    get "https://hub.spigotmc.org/jenkins/job/BuildTools/lastSuccessfulBuild/artifact/target/BuildTools.jar" -o BuildTools.jar
    for try in 1 2 3; do   # spigotmc.org arada bir bağlantıyı reddediyor
      java -jar BuildTools.jar --rev "$version" --output-dir "$work/out" > build.log 2>&1 && break
      [ "$try" = 3 ] && { tail -40 build.log; exit 1; }
      sleep 30
    done
    cp "$work"/out/spigot-*.jar "$out" ;;
esac
ls -l "$out"
