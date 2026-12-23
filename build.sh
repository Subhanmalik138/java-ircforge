#!/usr/bin/env bash
# Build script: compiles the project and (with "test") runs the JUnit suite.
# Requires JDK 17+ on PATH (or $HOME/workspace/.jdk).
set -euo pipefail

cd "$(dirname "$0")"

export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/.jdk}"
export PATH="$JAVA_HOME/bin:$PATH"

JUNIT_JAR="${JUNIT_JAR:-$HOME/workspace/.jars/junit-standalone.jar}"

javac -encoding UTF-8 --release 17 -d out/main $(find src/main/java -name '*.java')
echo "main compiled"

jar --create --file out/ircforge.jar --main-class com.subhanmalik.ircforge.Main -C out/main .
echo "jar built: out/ircforge.jar"

if [ "${1:-}" = "test" ]; then
    if [ ! -f "$JUNIT_JAR" ]; then
        echo "JUnit jar not found at $JUNIT_JAR; downloading from Maven Central..."
        mkdir -p "$(dirname "$JUNIT_JAR")"
        curl -sSL -o "$JUNIT_JAR" \
            "https://repo1.maven.org/maven2/org/junit/platform/junit-platform-console-standalone/1.11.4/junit-platform-console-standalone-1.11.4.jar"
    fi
    javac -encoding UTF-8 --release 17 -cp "out/main:$JUNIT_JAR" -d out/test $(find src/test/java -name '*.java')
    echo "tests compiled"
    java -jar "$JUNIT_JAR" execute -cp "out/main:out/test" --scan-classpath=out/test
fi
