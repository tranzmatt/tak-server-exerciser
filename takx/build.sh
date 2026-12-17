#!/usr/bin/env bash
# Build, test and package the tak-feeds TAKX plugin.
#   ./build.sh test                      compile core and run its unit tests (JDK only, no TAKX needed)
#   ./build.sh jar [--platform DIR]      build build/plugin.tak-feeds-<version>.jar against a TAKX install (default /opt/TAKX-CIV)
#   ./build.sh run-dev -- <args>         run the core feeds from the command line (see DevRun)
set -euo pipefail
cd "$(dirname "$0")"
REPO_ROOT="$(cd .. && pwd)"
CACHE=.cache
BUILD=build
VERSION="0.1.0"
JUNIT_VER=1.10.2
JUNIT="$CACHE/junit-platform-console-standalone-$JUNIT_VER.jar"
FIXTURES="$REPO_ROOT/feeds/python/tests/fixtures"
PLATFORM=/opt/TAKX-CIV

fetch_junit() {
  [ -f "$JUNIT" ] && return
  mkdir -p "$CACHE"
  echo "downloading JUnit $JUNIT_VER launcher..." >&2
  # Maven Central sometimes answers CI runners with 429; --retry waits (honouring Retry-After) and tries again.
  curl -fsSL --retry 5 --retry-max-time 120 -o "$JUNIT.part" \
    "https://repo1.maven.org/maven2/org/junit/platform/junit-platform-console-standalone/$JUNIT_VER/junit-platform-console-standalone-$JUNIT_VER.jar"
  mv "$JUNIT.part" "$JUNIT"
}

sources() { find "$1" -name '*.java' 2>/dev/null; }

compile_core() {
  rm -rf "$BUILD/core"; mkdir -p "$BUILD/core"
  # shellcheck disable=SC2046
  javac --release 17 -Xlint:all -Werror -d "$BUILD/core" $(sources core/src/main/java)
}

cmd="${1:-test}"; shift || true
case "$cmd" in
  test)
    fetch_junit
    compile_core
    rm -rf "$BUILD/core-test"; mkdir -p "$BUILD/core-test"
    # shellcheck disable=SC2046
    javac --release 17 -Xlint:all -Werror -cp "$BUILD/core:$JUNIT" -d "$BUILD/core-test" $(sources core/src/test/java)
    [ -d core/src/test/resources ] && cp -r core/src/test/resources/. "$BUILD/core-test/"
    java -Dfixtures.dir="$FIXTURES" -jar "$JUNIT" execute \
      --class-path "$BUILD/core:$BUILD/core-test" --scan-class-path "$BUILD/core-test" \
      --disable-banner --details=summary --fail-if-no-tests
    # The panel uses only the core and Swing, so it is tested here without TAKX (headless).
    rm -rf "$BUILD/plugin-test"; mkdir -p "$BUILD/plugin-test"
    # shellcheck disable=SC2046
    javac --release 17 -Xlint:all -Werror -cp "$BUILD/core:$JUNIT" -d "$BUILD/plugin-test" \
      plugin/src/main/java/io/github/tranzmatt/takfeeds/plugin/{FeedsPanel,PinOverlay,ClickGesture}.java $(sources plugin/src/test/java)
    java -Djava.awt.headless=true -jar "$JUNIT" execute \
      --class-path "$BUILD/core:$BUILD/plugin-test" --scan-class-path "$BUILD/plugin-test" \
      --disable-banner --details=summary --fail-if-no-tests
    ;;
  run-dev)
    compile_core
    [ "${1:-}" = "--" ] && shift
    java -cp "$BUILD/core" io.github.tranzmatt.takfeeds.core.DevRun "$@"
    ;;
  jar)
    while [ $# -gt 0 ]; do
      case "$1" in --platform) PLATFORM="$2"; shift 2;; *) echo "unknown option $1" >&2; exit 2;; esac
    done
    compile_core
    PLATFORM_JAR="$(ls "$PLATFORM"/load/platform-*.jar | head -1)"
    PLATFORM_VERSION="$(unzip -p "$PLATFORM_JAR" META-INF/MANIFEST.MF | tr -d '\r' | sed -n 's/^Implementation-Version: //p')"
    CP="$BUILD/core:$PLATFORM_JAR:$(find "$PLATFORM/lib" "$PLATFORM/modules" "$PLATFORM/load" -name '*.jar' 2>/dev/null | tr '\n' ':')"
    rm -rf "$BUILD/plugin"; mkdir -p "$BUILD/plugin"
    # shellcheck disable=SC2046
    javac --release 17 -proc:none -parameters -Xlint:-options -cp "$CP" -d "$BUILD/plugin" $(sources plugin/src/main/java)
    [ -d plugin/src/main/resources ] && cp -r plugin/src/main/resources/. "$BUILD/plugin/"
    cp -r "$BUILD/core/." "$BUILD/plugin/"
    {
      echo "Manifest-Version: 1.0"
      echo "Implementation-Version: $VERSION"
      echo "Build-Date: $(date -u +%Y-%m-%d)"
      echo "Built-By: plugin.tak-feeds"
      echo "Platform-Version: ${PLATFORM_VERSION:-unknown}"
    } > "$BUILD/MANIFEST.MF"
    OUT="$BUILD/plugin.tak-feeds-$VERSION.jar"
    jar --create --file "$OUT" --manifest "$BUILD/MANIFEST.MF" -C "$BUILD/plugin" .
    echo "built $OUT (platform $PLATFORM_VERSION)"
    ;;
  *) echo "usage: $0 test | jar [--platform DIR] | run-dev -- ARGS" >&2; exit 2;;
esac
