#!/usr/bin/env bash
# Runs the core tests with only a JDK, Postgres and jars from Debian/Ubuntu packages:
#   apt-get install postgresql openjdk-21-jdk libpostgresql-jdbc-java libhikaricp-java junit5
set -euo pipefail
# Core, admin page and demo. The Spring Boot starter needs Maven: mvn verify
# Other uses: ./run.sh demo    open the demo at http://localhost:8080
#             ./run.sh cost    measure what publishing costs the app
# One class only: ./run.sh -c=io.github.tanmay0922.webhooks.CrashTest
cd "$(dirname "$0")"
J=/usr/share/java
PG=$(ls -d /usr/lib/postgresql/*/bin | sort -V | tail -1)
LIBS=$(printf '%s:' $J/{postgresql,HikariCP,slf4j-api,slf4j-nop,junit-jupiter-api,junit-jupiter-engine,junit-jupiter-params,junit-platform-commons,junit-platform-engine,junit-platform-launcher,junit-platform-console,junit-platform-reporting,opentest4j,apiguardian-api,picocli,opentest4j-reporting-events,opentest4j-reporting-schema,univocity-parsers}.jar)
DATA=$(mktemp -d /tmp/webhooks-pg.XXXX)
as_pg() { if [ "$(id -u)" = 0 ]; then runuser -u postgres -- "$@"; else "$@"; fi; }
[ "$(id -u)" = 0 ] && chown postgres "$DATA"
PORT=${TEST_DB_PORT:-54329}
stop() { as_pg "$PG/pg_ctl" -D "$DATA/db" -m immediate stop >/dev/null 2>&1 || true; rm -r "$DATA"; }
trap stop EXIT
as_pg "$PG/initdb" -D "$DATA/db" -U postgres -A trust >/dev/null
OPTS="-p $PORT -c listen_addresses=127.0.0.1 -c unix_socket_directories=$DATA -c max_connections=100"
as_pg "$PG/pg_ctl" -D "$DATA/db" -o "$OPTS" -l "$DATA/log" -w start >/dev/null
export TEST_DB_URL="jdbc:postgresql://127.0.0.1:$PORT/postgres?user=postgres"
export TEST_DB_RESTART="$( [ "$(id -u)" = 0 ] && echo 'runuser -u postgres --' ) $PG/pg_ctl -D $DATA/db -m immediate -l $DATA/log -w restart"
mkdir -p build/main build/test
javac --release 21 -cp "$LIBS" -d build/main $(find core/src/main/java admin/src/main/java demo/src/main/java -name '*.java')
cp -r core/src/main/resources/. admin/src/main/resources/. demo/src/main/resources/. build/main/
javac --release 21 -cp "build/main:$LIBS" -d build/test $(find core/src/test/java admin/src/test/java -name '*.java')
case "${1:-}" in
  demo) DEMO_DB_URL=$TEST_DB_URL java -cp "build/main:$LIBS" io.github.tanmay0922.webhooks.demo.Demo; exit ;;
  cost) java -cp "build/main:build/test:$LIBS" io.github.tanmay0922.webhooks.HostCost; exit ;;
esac
java -Dstdout.encoding=UTF-8 -cp "build/main:build/test:$LIBS" org.junit.platform.console.ConsoleLauncher \
  execute "${@:---scan-classpath=build/test}" --disable-banner --details=tree --disable-ansi-colors
