#!/bin/sh
set -eu

# Use the libraries from the supplied GeoServer distribution for the offline build.
PLATFORM=${1:?extracted GeoServer platform required}
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
GEOSERVER_LIBS="$PLATFORM/webapps/geoserver/WEB-INF/lib/*:$PLATFORM/lib/*"
CLASSES="$HERE/build/classes"

# Remove classes from earlier builds before packaging the current sources.
rm -rf -- "$CLASSES"
mkdir -p "$CLASSES"
javac --release 17 -cp "$GEOSERVER_LIBS" -d "$CLASSES" \
    "$HERE"/src/main/java/org/kommonitor/geoserver/*.java
cp -R "$HERE/src/main/resources/." "$CLASSES/"
jar --create --date=2020-01-01T00:00:00Z \
    --file "$HERE/build/kommonitor-datastore.jar" -C "$CLASSES" .
