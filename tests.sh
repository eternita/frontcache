#!/bin/sh

# Runs the end-to-end suite. Can be invoked from anywhere; gradle runs from the
# repo root and the :frontcache-tests: subproject holds the servers + suite.
ROOT_DIR=$(cd "$(dirname "$0")" && pwd)
TESTS_DIR="$ROOT_DIR/frontcache-tests"
cd "$ROOT_DIR" || exit 1

# cleanup cache dirs & logs
# for filter
rm -rf "$TESTS_DIR"/FRONTCACHE_HOME_FILTER/cache/l2-lucene-index/*
rm -rf "$TESTS_DIR"/FRONTCACHE_HOME_FILTER/logs/*

# for standalone test server
rm -rf "$TESTS_DIR"/FRONTCACHE_HOME_STANDALONE/cache/l2-lucene-index/*
rm -rf "$TESTS_DIR"/FRONTCACHE_HOME_STANDALONE/logs/*
# fallback2.txt is fetched from its init URL at engine startup - but only when it is ABSENT
rm -f "$TESTS_DIR"/FRONTCACHE_HOME_FILTER/fallbacks/fallback2.txt
rm -f "$TESTS_DIR"/FRONTCACHE_HOME_STANDALONE/fallbacks/fallback2.txt
# set-config backs a config file up before writing it; the config-write tests restore the file
# itself, but the timestamped copies accumulate
rm -f "$TESTS_DIR"/FRONTCACHE_HOME_FILTER/conf/*.backup-*
rm -f "$TESTS_DIR"/FRONTCACHE_HOME_STANDALONE/conf/*.backup-*
# the cache warmer's checkpoint and failed-entry lists, and any list a warmer test left behind
rm -rf "$TESTS_DIR"/FRONTCACHE_HOME_FILTER/warmer/.state "$TESTS_DIR"/FRONTCACHE_HOME_STANDALONE/warmer/.state
rm -f "$TESTS_DIR"/FRONTCACHE_HOME_FILTER/warmer/e2e-warm*.txt "$TESTS_DIR"/FRONTCACHE_HOME_STANDALONE/warmer/e2e-warm*.txt
# the licensing usage log (FRONTCACHE_HOME/usage/usage-*.log) - the instance id is kept, so a node stays one
# instance across runs, which is what it is
rm -f "$TESTS_DIR"/FRONTCACHE_HOME_FILTER/usage/usage-*.log "$TESTS_DIR"/FRONTCACHE_HOME_STANDALONE/usage/usage-*.log
# the management keys ManagementKeyTests and McpTests write and remove (2.17.0) - a run stopped half-way must not leave a node
# keyed by a file the next run does not expect
rm -f "$TESTS_DIR"/FRONTCACHE_HOME_FILTER/conf/management-keys.conf "$TESTS_DIR"/FRONTCACHE_HOME_STANDALONE/conf/management-keys.conf
# end cleanup cache dirs & logs

# stop gradle daemons
./gradlew -stop

# Start the two embedded Jetty 12 servers:
#   FC webfilter + web app (:8080)  <-  FC standalone reverse-proxy (:9080)
# Each start task blocks until the server prints its "started successfully" line,
# then leaves the server JVM running in the background.
./gradlew :frontcache-tests:clean :frontcache-tests:startWebfilterFrontcache
./gradlew :frontcache-tests:startStandaloneFrontcache
# The Community console (:7090), which CommunityEditionTests checks for Pro screens. Not 7080: that is
# where a developer's own console usually runs.
./gradlew :frontcache-tests:startConsole

./gradlew :frontcache-tests:end2endTests

# Stop the servers with SIGTERM first so their JVM shutdown hooks run — that is what
# flushes each one's jacoco .exec file. SIGKILL only as a fallback for a hung JVM.
echo "Stopping embedded Jetty servers ..."
for port in 9080 8080 7090; do
	pids=$(lsof -ti tcp:$port)
	[ -n "$pids" ] || continue
	echo "$pids" | xargs kill 2>/dev/null
done
# Each server JVM flushes its jacoco .exec from a shutdown hook. Wait for both files to
# appear and stop growing, then force the JVMs down: they hold non-daemon threads and do
# not exit on their own after the hook runs, so waiting on the ports would only stall.
STANDALONE_EXEC="$TESTS_DIR/build/jacoco/standaloneJetty.exec"
WEBFILTER_EXEC="$TESTS_DIR/build/jacoco/webfilterJetty.exec"
prev=""
i=0
while [ $i -lt 20 ]; do
	if [ -f "$STANDALONE_EXEC" ] && [ -f "$WEBFILTER_EXEC" ]; then
		cur=$(( $(wc -c < "$STANDALONE_EXEC") + $(wc -c < "$WEBFILTER_EXEC") ))
		[ "$cur" = "$prev" ] && break
		prev=$cur
	fi
	sleep 1
	i=$((i + 1))
done
for port in 9080 8080 7090; do
	pids=$(lsof -ti tcp:$port)
	[ -n "$pids" ] || continue
	echo "$pids" | xargs kill -9 2>/dev/null
done
echo "Embedded Jetty servers have been stopped"
# a run stopped half-way leaves no node keyed by a test's file
rm -f "$TESTS_DIR"/FRONTCACHE_HOME_FILTER/conf/management-keys.conf "$TESTS_DIR"/FRONTCACHE_HOME_STANDALONE/conf/management-keys.conf

# Coverage report. Runs AFTER the kill above, because the server JVMs only write their
# .exec files on shutdown — running it earlier would report 0% for all engine-side code.
./gradlew :frontcache-tests:jacocoIntegrationTestReport

# cleanup / stop gradle daemons
./gradlew -stop
