#!/bin/sh
# Our bootstrap: gradle-wrapper.jar is not in this repo, so use a
# system Gradle if present, otherwise download the pinned version
# from gradle/wrapper/gradle-wrapper.properties (9.7.1) once.
set -e
if command -v gradle >/dev/null 2>&1; then
    exec gradle "$@"
fi
GRADLE_VERSION="9.7.1"
GRADLE_HOME="/tmp/gradle-$GRADLE_VERSION"
if [ ! -x "$GRADLE_HOME/bin/gradle" ]; then
    echo "Downloading Gradle $GRADLE_VERSION..." >&2
    TMP_ZIP="/tmp/gradle-$GRADLE_VERSION-bin.zip"
    curl -fsSL -o "$TMP_ZIP" \
        "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip"
    python3 -c "import zipfile,sys; zipfile.ZipFile(sys.argv[1]).extractall('/tmp')" "$TMP_ZIP"
    chmod +x "$GRADLE_HOME/bin/gradle"
fi
exec "$GRADLE_HOME/bin/gradle" "$@"
