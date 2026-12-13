#!/bin/bash
set -e

echo "I am '$(whoami)'"
qgis_process -v

echo "Downloading newest mapping data."
kart clone https://github.com/pf-wikis/mapping-data.git /w/data

echo "Compiling tiles"
cd /w/tile-compiler
mvn -B compile package -DskipTests
java -jar target/tile-compiler.jar compileTiles -maxZoom 16 -prodDetail -mappingDataFile ../data/data.gpkg -cacheDir /w/cache
cd /w

echo "Building frontend and running render tests"
datahash=`expr $(date +%s) / 60`
cd /w/frontend
test -d node_modules/@playwright/test || npm ci
# Both builds write to dist and Vite empties it first. Run the test build
# before the production build so the deployable production artifacts are
# what remain in dist.
npm run build:test
npm run test:render
npm run build
cd /w

# copy results to output
echo "Copying results"
cp -rf frontend/dist/* /w/output/

# clean up old files
echo "Cleaning old files"
find /w/output -mtime +14 -type f -delete
find /w/output -type d -empty -delete

# link latest
cd /w/output
HASH="$(cat ./latest.json)"
# Remove a stale real directory (e.g. left by an older build) so ln cannot
# create the link inside it instead of replacing it.
rm -rf ./latest
ln -s "./$HASH" ./latest
