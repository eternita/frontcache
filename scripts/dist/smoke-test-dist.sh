#!/usr/bin/env bash
#
# Boot test for the distribution archives.
#
# Unpacks each zip into a temp directory and starts it exactly the way a customer would - from
# the unpacked launcher, with nothing from this repo on the classpath. The server and the console
# must come up and accept TCP connections; the MCP server, which listens on nothing, must hold a
# session on stdin and stdout.
#
# This is the check `verifyDist` cannot do: verifyDist reads the archive's entry list,
# this proves the bundle actually runs. It needs a JDK 25 and two free ports, which is
# why it is a script driven from the release checklist rather than a build task.
#
#   ./scripts/dist/smoke-test-dist.sh                 # test every bundle
#   ./scripts/dist/smoke-test-dist.sh server          # server only
#   ./scripts/dist/smoke-test-dist.sh console         # console only
#   ./scripts/dist/smoke-test-dist.sh mcp             # MCP server only
#   ./scripts/dist/smoke-test-dist.sh mcp-image <image>   # the same session with the container image
#
# Env: FC_SMOKE_PORT (default 19080), FC_CONSOLE_SMOKE_PORT (default 17080),
#      FRONTCACHE_JAVA_HOME (JDK to run with), KEEP_TMP=1 (don't delete the temp dir)
#
set -euo pipefail

SCRIPT_DIR="$(cd -P "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

VERSION="$(sed -n 's/^version=//p' "$REPO_ROOT/version.properties" | tr -d '[:space:]')"
[ -n "$VERSION" ] || { echo >&2 "ERROR: could not read version from version.properties"; exit 1; }

WHAT="${1:-all}"
SERVER_PORT="${FC_SMOKE_PORT:-19080}"
CONSOLE_PORT="${FC_CONSOLE_SMOKE_PORT:-17080}"
STARTUP_TIMEOUT=60

TMP="$(mktemp -d "${TMPDIR:-/tmp}/fc-smoke.XXXXXX")"
cleanup() {
  [ -n "${SERVER_PID:-}" ] && kill "$SERVER_PID" 2>/dev/null || true
  [ -n "${CONSOLE_PID:-}" ] && kill "$CONSOLE_PID" 2>/dev/null || true
  [ -n "${MCP_PID:-}" ] && kill "$MCP_PID" 2>/dev/null || true
  if [ "${KEEP_TMP:-0}" = "1" ]; then
    echo "temp dir kept: $TMP"
  else
    rm -rf "$TMP"
  fi
}
trap cleanup EXIT

fail() { echo >&2 "FAIL: $*"; exit 1; }

# Wait until $1 appears in the log file $2, or the process $3 dies, or we time out.
wait_for_line() {
  local needle="$1" logfile="$2" pid="$3" waited=0
  while [ "$waited" -lt "$STARTUP_TIMEOUT" ]; do
    grep -qF "$needle" "$logfile" 2>/dev/null && return 0
    kill -0 "$pid" 2>/dev/null || { echo "--- log ---"; cat "$logfile"; return 1; }
    sleep 1
    waited=$((waited + 1))
  done
  echo "--- log ---"; cat "$logfile"
  return 1
}

# TCP connect check via bash's /dev/tcp, so we don't depend on curl/nc flavours.
tcp_check() {
  local port="$1"
  (exec 3<>"/dev/tcp/127.0.0.1/$port" && exec 3>&-) 2>/dev/null
}

unpack() {
  local zip="$1"
  [ -f "$zip" ] || fail "archive not found: $zip  (run ./gradlew dist first)"
  echo ">>> unpacking $(basename "$zip")"
  unzip -q "$zip" -d "$TMP"
}

# ---- server ------------------------------------------------------------------
if [ "$WHAT" = "all" ] || [ "$WHAT" = "server" ]; then
  unpack "$REPO_ROOT/frontcache-server/build/distributions/frontcache-server-$VERSION.zip"
  HOME_DIR="$TMP/frontcache-server-$VERSION"

  [ -x "$HOME_DIR/server/bin/frontcache" ] || fail "server/bin/frontcache is not executable in the archive"
  [ -x "$HOME_DIR/bin/frontcache" ]        || fail "bin/frontcache is not executable in the archive"

  echo ">>> starting the standalone server on :$SERVER_PORT"
  FRONTCACHE_HTTP_PORT="$SERVER_PORT" "$HOME_DIR/bin/frontcache" > "$TMP/server.log" 2>&1 &
  SERVER_PID=$!

  wait_for_line "has been started successfully" "$TMP/server.log" "$SERVER_PID" \
    || fail "server did not start within ${STARTUP_TIMEOUT}s"
  tcp_check "$SERVER_PORT" || fail "server is not accepting connections on :$SERVER_PORT"

  # the launcher writes into the UNPACKED FRONTCACHE_HOME, not into the repo
  [ -d "$HOME_DIR/FRONTCACHE_HOME/logs" ] || fail "FRONTCACHE_HOME/logs was not created"

  echo ">>> stopping the server"
  kill "$SERVER_PID"; wait "$SERVER_PID" 2>/dev/null || true
  SERVER_PID=""
  echo "OK: frontcache-server-$VERSION.zip boots from a clean unpack"
fi

# ---- console -----------------------------------------------------------------
if [ "$WHAT" = "all" ] || [ "$WHAT" = "console" ]; then
  unpack "$REPO_ROOT/frontcache-console/build/distributions/frontcache-console-$VERSION.zip"
  CONSOLE_DIR="$TMP/frontcache-console-$VERSION"

  [ -x "$CONSOLE_DIR/bin/frontcache-console" ] || fail "bin/frontcache-console is not executable in the archive"

  echo ">>> starting the console on :$CONSOLE_PORT"
  FRONTCACHE_CONSOLE_PORT="$CONSOLE_PORT" "$CONSOLE_DIR/bin/frontcache-console" > "$TMP/console.log" 2>&1 &
  CONSOLE_PID=$!

  wait_for_line "has been started successfully" "$TMP/console.log" "$CONSOLE_PID" \
    || fail "console did not start within ${STARTUP_TIMEOUT}s"
  tcp_check "$CONSOLE_PORT" || fail "console is not accepting connections on :$CONSOLE_PORT"

  echo ">>> stopping the console"
  kill "$CONSOLE_PID"; wait "$CONSOLE_PID" 2>/dev/null || true
  CONSOLE_PID=""
  echo "OK: frontcache-console-$VERSION.zip boots from a clean unpack"
fi

# ---- MCP server --------------------------------------------------------------
# One session as a client holds it, with an edge that does not answer: that is what gets logged, and a
# log line on stdout is what would end a client's session.
#   mcp_session <command> [<argument>...]
mcp_session() {
  local in="$TMP/mcp.in" out="$TMP/mcp.out" err="$TMP/mcp.err" waited=0
  rm -f "$in" && mkfifo "$in"
  FRONTCACHE_EDGES="http://127.0.0.1:1" FRONTCACHE_API_KEY="smoke-test-key" "$@" < "$in" > "$out" 2> "$err" &
  MCP_PID=$!
  exec 4> "$in"
  cat >&4 <<'JSON'
{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"smoke-test","version":"0"}}}
{"jsonrpc":"2.0","method":"notifications/initialized"}
{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}
{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"list-edges","arguments":{}}}
{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"check-config","arguments":{"file":"guard-rules","content":"loud | uri~^/search ; rate:30/1m | reject:429 | dry-run"}}}
JSON
  # in whatever order they are answered
  while [ "$(grep -c '"id":[1234]' "$out" || true)" -lt 4 ]; do
    [ "$waited" -lt "$STARTUP_TIMEOUT" ] && kill -0 "$MCP_PID" 2>/dev/null \
      || { exec 4>&-; echo "--- stdout ---"; cut -c1-300 "$out"; echo "--- stderr ---"; cat "$err"; fail "the MCP server did not answer"; }
    sleep 1
    waited=$((waited + 1))
  done
  exec 4>&-          # the client leaves: the process must end by itself
  wait "$MCP_PID" || fail "the MCP server ended with an error: $(cat "$err")"
  MCP_PID=""

  ! grep -v '^{"jsonrpc":"2.0"' "$out" || fail "stdout carries something that is not the protocol"
  grep '"id":2' "$out" | grep -q '"name":"list-edges"' || fail "tools/list does not list the tools"
  grep '"id":2' "$out" | grep -q '"name":"set-config"' && fail "a change is listed without its switch"
  grep '"id":3' "$out" | grep -q '"outcome":"unreachable"' || fail "the dead edge is not reported as unreachable"
  # the node's own rule parser, which needs what the launcher puts on its class path
  grep '"id":4' "$out" | grep -q '"ok":true' || fail "a valid rule did not pass the check: $(grep '"id":4' "$out")"
  ! grep -q 'smoke-test-key' "$out" "$err" || fail "the key is in the output"
}

if [ "$WHAT" = "all" ] || [ "$WHAT" = "mcp" ]; then
  unpack "$REPO_ROOT/frontedge-mcp/build/distributions/frontedge-mcp-$VERSION.zip"
  MCP_DIR="$TMP/frontedge-mcp-$VERSION"

  [ -x "$MCP_DIR/bin/frontedge-mcp" ] || fail "bin/frontedge-mcp is not executable in the archive"
  case "$(ls -l "$MCP_DIR/conf/frontedge-mcp.conf")" in
    -rw-------*) ;;
    *) fail "conf/frontedge-mcp.conf is readable by others, so the program would refuse it" ;;
  esac

  echo ">>> holding a session with the MCP server"
  mcp_session "$MCP_DIR/bin/frontedge-mcp"
  echo "OK: frontedge-mcp-$VERSION.zip holds a session from a clean unpack"
fi

if [ "$WHAT" = "mcp-image" ]; then
  IMAGE="${2:?mcp-image needs an image: pavlikovskiy/frontedge-mcp:<tag>}"
  echo ">>> holding a session with $IMAGE"
  mcp_session docker run -i --rm -e FRONTCACHE_EDGES -e FRONTCACHE_API_KEY "$IMAGE"
  echo "OK: $IMAGE holds a session"
fi

echo ">>> smoke test passed"
