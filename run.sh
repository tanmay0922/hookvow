#!/usr/bin/env bash
# Starts a throwaway Postgres, then runs one of:
#   ./run.sh          all tests
#   ./run.sh demo     the demo, at http://localhost:8080
#   ./run.sh cost     measures what publishing costs the app
#   ./run.sh soak     two minutes of everything going wrong at once (SOAK_SECONDS=600 for longer)
#
# Mac:     brew install openjdk@21 maven postgresql@16
# Ubuntu:  apt-get install postgresql openjdk-21-jdk maven
#
# Without Maven, Ubuntu can use packaged libraries instead (everything except the Spring Boot starter):
#   apt-get install postgresql openjdk-21-jdk libpostgresql-jdbc-java libhikaricp-java junit5
#   ./run.sh -c=io.github.tanmay0922.hookvow.CrashTest     one class only
set -euo pipefail
cd "$(dirname "$0")"

PG=${PG_BIN:-}
for d in /usr/lib/postgresql/*/bin /opt/homebrew/opt/postgresql@*/bin /usr/local/opt/postgresql@*/bin; do
  if [ -z "${PG_BIN:-}" ] && [ -x "$d/initdb" ]; then PG=$d; fi
done
if [ -z "$PG" ]; then echo "Postgres was not found. Install it (see the top of this script) or set PG_BIN." >&2; exit 1; fi

DATA=$(mktemp -d /tmp/hookvow-pg.XXXXXX)
as_pg() { if [ "$(id -u)" = 0 ]; then runuser -u postgres -- "$@"; else "$@"; fi; }
if [ "$(id -u)" = 0 ]; then chown postgres "$DATA"; fi
PORT=${TEST_DB_PORT:-54329}
stop() { as_pg "$PG/pg_ctl" -D "$DATA/db" -m immediate stop >/dev/null 2>&1 || true; rm -r "$DATA"; }
trap stop EXIT
as_pg "$PG/initdb" -D "$DATA/db" -U postgres -A trust --locale=C -E UTF8 >/dev/null
OPTS="-p $PORT -c listen_addresses=127.0.0.1 -c unix_socket_directories=$DATA -c max_connections=100"
as_pg "$PG/pg_ctl" -D "$DATA/db" -o "$OPTS" -l "$DATA/log" -w start >/dev/null
export TEST_DB_URL="jdbc:postgresql://127.0.0.1:$PORT/postgres?user=postgres"
RESTART="$PG/pg_ctl -D $DATA/db -m immediate -l $DATA/log -w restart"
if [ "$(id -u)" = 0 ]; then RESTART="runuser -u postgres -- $RESTART"; fi
export TEST_DB_RESTART=$RESTART
export DEMO_DB_URL=$TEST_DB_URL
MAIN=io.github.tanmay0922.hookvow

if command -v mvn >/dev/null && [ -z "${NO_MAVEN:-}" ]; then
  classpath() {   # module, scope
    mvn -q -B install -DskipTests >&2
    mvn -q -B -pl "$1" dependency:build-classpath -Dmdep.includeScope="$2" -Dmdep.outputFile="$DATA.cp" >&2
    cat "$DATA.cp"; rm "$DATA.cp"
  }
  case "${1:-}" in
    demo) CP=$(classpath demo runtime); java -cp "demo/target/classes:$CP" $MAIN.demo.Demo ;;
    cost) CP=$(classpath core test); java -cp "core/target/classes:core/target/test-classes:$CP" $MAIN.HostCost ;;
    soak) CP=$(classpath core test); java -cp "core/target/classes:core/target/test-classes:$CP" $MAIN.Soak ;;
    *) mvn -B verify "$@" ;;
  esac
  exit
fi

J=/usr/share/java
if [ ! -e $J/postgresql.jar ]; then echo "Install Maven first (see the top of this script)." >&2; exit 1; fi
LIBS=$(printf '%s:' $J/{postgresql,HikariCP,slf4j-api,slf4j-nop,junit-jupiter-api,junit-jupiter-engine,junit-jupiter-params,junit-platform-commons,junit-platform-engine,junit-platform-launcher,junit-platform-console,junit-platform-reporting,opentest4j,apiguardian-api,picocli,opentest4j-reporting-events,opentest4j-reporting-schema,univocity-parsers}.jar)
mkdir -p build/main build/test
javac --release 21 -cp "$LIBS" -d build/main $(find core/src/main/java admin/src/main/java demo/src/main/java -name '*.java')
cp -r core/src/main/resources/. admin/src/main/resources/. demo/src/main/resources/. build/main/
javac --release 21 -cp "build/main:$LIBS" -d build/test $(find core/src/test/java admin/src/test/java -name '*.java')
case "${1:-}" in
  demo) java -cp "build/main:$LIBS" $MAIN.demo.Demo ;;
  cost) java -cp "build/main:build/test:$LIBS" $MAIN.HostCost ;;
  soak) java -cp "build/main:build/test:$LIBS" $MAIN.Soak ;;
  *) java -Dstdout.encoding=UTF-8 -cp "build/main:build/test:$LIBS" org.junit.platform.console.ConsoleLauncher \
       execute "${@:---scan-classpath=build/test}" --disable-banner --details=tree --disable-ansi-colors ;;
esac
