#!/bin/bash
# The emulator can start adb before a test runs. Cover both at the SDK path.
set -euo pipefail
cd "${FORGE_ANDROID:-$HOME/.local/share/forge/android}/sdk/platform-tools"
if [[ ! -f adb || ! -x adb || -L adb ]]; then
  echo "Expected an executable adb file in $PWD" >&2
  exit 1
fi

# Keep the Google binary named adb so process and socket reports identify it.
# An SDK update may have replaced the launcher with a fresh binary.
if [[ $(head -c 4 adb) == $'\x7fELF' ]] &&
    grep -aqF 'Android Debug Bridge version' adb && grep -zFxq 'ADB_MDNS' adb; then
  mkdir -p .forge-local
  if ! cmp -s adb .forge-local/adb; then
    cp -p --backup=numbered adb .forge-local/adb
    cmp adb .forge-local/adb
  fi
elif ! head -c 64 adb | grep -axq '# Forge local adb' || [[ ! -x .forge-local/adb ]]; then
  echo "Unrecognised adb or missing original in $PWD. Check platform-tools." >&2
  exit 1
fi

launcher=$(mktemp .adb.XXXXXXXX)
trap 'rm -f -- "${launcher:?}"' EXIT
cat > "$launcher" <<'LAUNCH'
#!/bin/bash
# Forge local adb
set -eu
# adb treats a literal 127.0.0.1 as remote and refuses to start its server.
export ADB_SERVER_SOCKET=tcp:localhost:5037 ADB_MDNS=0 ADB_MDNS_AUTO_CONNECT=0
unset ANDROID_ADB_SERVER_ADDRESS ANDROID_ADB_SERVER_PORT
# Inspect global options only. Commands such as "shell am start -a" need -a.
args=("$@")
while (( $# )); do
  case "$1" in
    -a*|-L*|-H*) echo "Forge adb only uses the local server" >&2; exit 2 ;;
    -s|-t|-P|--one-device) shift ;;
    -*) ;;
    *) break ;;
  esac
  shift
done
exec "$(dirname "$0")/.forge-local/adb" "${args[@]}"
LAUNCH
chmod 755 "$launcher"
mv -fT "$launcher" adb
