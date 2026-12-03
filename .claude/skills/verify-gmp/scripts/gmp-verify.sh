#!/usr/bin/env bash
# Drive a real GMP instance for verification. See ../SKILL.md for usage.
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd)"
HOME_DIR="${VERIFY_GMP_HOME:-$HOME/.cache/verify-gmp}"
CURRENT="$HOME_DIR/current"
TESTER_JAR="$REPO/giapi-tester/target/giapi-tester.jar"
BROKER_PORT=61616
FIXED_PORTS="61616 61613 2098 2099 8088"

die() { echo "verify-gmp: $*" >&2; exit 1; }

run_dir() {
  [ -L "$CURRENT" ] || die "no current run; launch first"
  readlink "$CURRENT"
}

# Runs a command with a deadline; macOS has no coreutils timeout by default.
with_timeout() {
  local secs="$1"; shift
  "$@" &
  local pid=$!
  # The watcher must not hold the caller's stdout, or a downstream pipe waits for it.
  ( sleep "$secs"; kill -TERM "$pid" 2>/dev/null ) >/dev/null 2>&1 &
  local watcher=$!
  local rc=0
  wait "$pid" || rc=$?
  kill "$watcher" 2>/dev/null || true
  wait "$watcher" 2>/dev/null || true
  return "$rc"
}

port_owner() {
  { lsof -nP -iTCP:"$1" -sTCP:LISTEN -t 2>/dev/null || true; } | head -1
}

cmd_build() {
  mkdir -p "$HOME_DIR"
  (cd "$REPO" && mvn -q -DskipTests install -pl gmp-main,giapi-tester -am)
  (cd "$REPO" && mvn -q -o -pl gmp-main dependency:build-classpath \
      -Dmdep.outputFile="$HOME_DIR/classpath.txt")
  [ -f "$TESTER_JAR" ] || die "missing $TESTER_JAR after build"
  echo "built; classpath in $HOME_DIR/classpath.txt"
}

write_verify_config() {
  local conf="$1" data="$2"
  local svc="$conf/services"
  cat > "$svc/edu.gemini.aspen.gmp.services.properties.SimplePropertyHolder-default.cfg" <<EOF
GMP_HOST_NAME = localhost
DHS_ANCILLARY_DATA_PATH = $data/src
DHS_SCIENCE_DATA_PATH = $data/src
DHS_PERMANENT_SCIENCE_DATA_PATH = $data/dest
DHS_INTERMEDIATE_DATA_PATH = $data/src
DEFAULT =
APPEND_FITS_EXTENSION = true
EOF
  # setOwner/setPermissions need sudo and a gemdhs user; off for local runs.
  cat > "$svc/edu.gemini.aspen.gds.GdsConfiguration-default.cfg" <<EOF
keywordsConfiguration=\${conf.base}/gds-keywords-verify.conf
observation.cleanupRate=1 hour
observation.lifespan=12 hours
observation.event.retries=3
observation.event.sleep=1 second
keyword.collection.retries=3
keyword.collection.sleep=1 second
seqexec.server.port=8088
seqexec.server.host=127.0.0.1
fits.setOwner=false
fits.setPermissions=false
fits.deleteOriginal=true
EOF
  cat > "$conf/gds-keywords-verify.conf" <<'EOF'
# Keywords for verify-gmp runs. Columns as in gds-keywords.conf.
GPI  OBS_PREP       SIMPLE    0  STRING  F  T         INSTRUMENT  gpi:test       0  ""  "File does conform to FITS standard"
GPI  OBS_PREP       VERCONST  0  STRING  T  VERIFIED  CONSTANT    NONE           0  ""  "Constant written by verify-gmp"
GPI  OBS_START_ACQ  VERSTAT   0  STRING  T  NOTSET    STATUS      verify:filter  0  ""  "Status item collected by GDS"
GPI  OBS_PREP       VERSEQ    0  STRING  F  NOSEQ     SEQEXEC     NONE           0  ""  "Keyword sent by seqexec over HTTP"
EOF
}

cmd_launch() {
  [ -f "$HOME_DIR/classpath.txt" ] || die "run build first"
  for p in $FIXED_PORTS; do
    local owner; owner="$(port_owner "$p")"
    [ -z "$owner" ] || die "port $p already held by pid $owner; refusing to start a second GMP (the tester only talks to $BROKER_PORT)"
  done
  local id="${1:-$(date +%Y%m%d-%H%M%S)}"
  local dir="$HOME_DIR/runs/$id"
  [ ! -e "$dir" ] || die "run $dir exists"
  mkdir -p "$dir/logs" "$dir/evidence" "$dir/data/src" "$dir/data/dest"
  cp -R "$REPO/src/main/config" "$dir/conf"
  write_verify_config "$dir/conf" "$dir/data"
  ln -sfn "$dir" "$CURRENT"

  # Started directly (no subshell) so $! is the JVM itself, the pid that owns the ports.
  nohup java \
      -Dconf.base="$dir/conf" \
      -Dlogs.dir="$dir/logs" \
      -Dlogback.configurationFile="$dir/conf/logback.xml" \
      -cp "$REPO/gmp-main/target/classes:$(cat "$HOME_DIR/classpath.txt")" \
      edu.gemini.aspen.gmp.main.GmpMain < /dev/null > "$dir/logs/stdout.log" 2>&1 &
  echo $! > "$dir/gmp.pid"
  echo "launched pid $(cat "$dir/gmp.pid") in $dir"

  local deadline=$((SECONDS + 90))
  until grep -q "GMP started" "$dir/logs/gmp.log" 2>/dev/null; do
    kill -0 "$(cat "$dir/gmp.pid")" 2>/dev/null || die "GMP exited during startup; see $dir/logs"
    [ $SECONDS -lt $deadline ] || die "no 'GMP started' within 90s; see $dir/logs/gmp.log"
    sleep 1
  done
  # Usable means a status round trip through the broker works, not just the log line.
  until tester -set verify:ready -type STRING -value up >/dev/null 2>&1 \
        && tester -get verify:ready 2>/dev/null | grep -q 'value=up'; do
    [ $SECONDS -lt $deadline ] || die "status round trip never succeeded; see $dir/logs/gmp.log"
    sleep 1
  done
  echo "ready: $dir"
}

cmd_doctor() {
  local dir; dir="$(run_dir)"
  local pid; pid="$(cat "$dir/gmp.pid" 2>/dev/null || true)"
  local ok=0
  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then echo "ok   process $pid alive"
  else echo "FAIL process ${pid:-?} not running"; ok=1; fi
  local owner; owner="$(port_owner $BROKER_PORT)"
  if [ "$owner" = "$pid" ]; then echo "ok   broker port $BROKER_PORT owned by our pid"
  else echo "FAIL broker port $BROKER_PORT owned by '${owner:-nobody}', not $pid"; ok=1; fi
  if grep -q "GMP started" "$dir/logs/gmp.log" 2>/dev/null; then echo "ok   log says GMP started"
  else echo "FAIL no 'GMP started' in $dir/logs/gmp.log"; ok=1; fi
  if with_timeout 20 java -jar "$TESTER_JAR" -get verify:ready 2>/dev/null | grep -q 'value=up'; then
    echo "ok   status gateway answers"
  else echo "FAIL status gateway did not return verify:ready"; ok=1; fi
  echo "run dir: $dir"
  return $ok
}

# Plain tester call with a deadline; prints the tester's stdout.
tester() {
  with_timeout "${TESTER_TIMEOUT:-30}" java -jar "$TESTER_JAR" "$@"
}

# Tester call whose command line and output are appended to the evidence transcript.
cmd_drive() {
  local dir; dir="$(run_dir)"
  local log="$dir/evidence/transcript.txt"
  { echo "\$ giapi-tester $*"; } >> "$log"
  local rc=0
  tester "$@" 2>&1 | tee -a "$log" || rc=$?
  echo "[exit ${rc}]" >> "$log"
  return "$rc"
}

# Writes a minimal valid FITS file (primary header only) where GDS reads its input.
cmd_fits() {
  local dir; dir="$(run_dir)"
  local label="${1:?usage: fits <data-label>}"
  local out="$dir/data/src/$label"
  {
    printf '%-80s' "SIMPLE  =                    T / conforms to FITS standard"
    printf '%-80s' "BITPIX  =                    8 / bits per pixel"
    printf '%-80s' "NAXIS   =                    0 / no data"
    printf '%-80s' "END"
  } > "$out"
  local size; size=$(wc -c < "$out")
  local pad=$(( (2880 - size % 2880) % 2880 ))
  head -c "$pad" /dev/zero | tr '\0' ' ' >> "$out"
  echo "$out"
}

# Prints the primary header cards of the GDS output file and saves them as evidence.
cmd_header() {
  local dir; dir="$(run_dir)"
  local label="${1:?usage: header <data-label>}"
  local file="$dir/data/dest/$label"
  [ -f "$file" ] || die "no GDS output at $file"
  fold -w80 "$file" | sed -n '/^END /q;p' | sed -e '$a\' | tee "$dir/evidence/$label.header.txt"
}

cmd_events() {
  local label="${1:?usage: events <data-label>}"
  for ev in OBS_PREP OBS_START_ACQ OBS_END_ACQ OBS_START_READOUT OBS_END_READOUT \
            OBS_START_DSET_WRITE OBS_END_DSET_WRITE EXT_END_OBS; do
    cmd_drive -sendObsEvent "$ev" -dataLabel "$label"
  done
}

cmd_stop() {
  [ -L "$CURRENT" ] || { echo "no current run"; return 0; }
  local dir; dir="$(readlink "$CURRENT")"
  local pid; pid="$(cat "$dir/gmp.pid" 2>/dev/null || true)"
  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
    kill -TERM "$pid"
    for _ in $(seq 1 30); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
    kill -0 "$pid" 2>/dev/null && kill -KILL "$pid"
    echo "stopped pid $pid"
  fi
  cp "$dir"/logs/*.log "$dir/evidence/" 2>/dev/null || true
  cp "$dir"/data/dest/* "$dir/evidence/" 2>/dev/null || true
  rm -rf "$dir/conf" "$dir/data" "$dir/gmp.pid"
  rm -f "$CURRENT"
  echo "evidence kept in $dir/evidence"
}

case "${1:-}" in
  build)  shift; cmd_build "$@" ;;
  launch) shift; cmd_launch "$@" ;;
  doctor) shift; cmd_doctor "$@" ;;
  drive)  shift; cmd_drive "$@" ;;
  fits)   shift; cmd_fits "$@" ;;
  events) shift; cmd_events "$@" ;;
  header) shift; cmd_header "$@" ;;
  stop)   shift; cmd_stop "$@" ;;
  dir)    run_dir ;;
  *) echo "usage: gmp-verify.sh build|launch [id]|doctor|drive <tester args>|fits <label>|events <label>|header <label>|stop|dir" >&2; exit 2 ;;
esac
