#!/bin/sh
# Gradle wrapper launcher for StreamBoxTV.
# Delegates to gradle/wrapper/gradle-wrapper.jar, which reads
# gradle/wrapper/gradle-wrapper.properties for the distribution to download.
APP_HOME=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
exec java -jar "$APP_HOME/gradle/wrapper/gradle-wrapper.jar" "$@"
