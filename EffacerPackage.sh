#!/bin/bash
# À lancer depuis le dossier du projet : config.properties et log4j2.xml y sont lus.
cd "$(dirname "$0")" || exit 1
exec java -cp .:ojdbc8.jar:log4j-api-2.24.1.jar:log4j-core-2.24.1.jar EffacerPackage
