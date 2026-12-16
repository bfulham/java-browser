#!/usr/bin/env bash
# Compiles the applet host and the demo applets. Needs a JDK (11+; 17 or 21 recommended).
set -euo pipefail
cd "$(dirname "$0")/.."
command -v javac >/dev/null || { echo "javac not found: install a JDK (e.g. 'sudo apt install openjdk-21-jdk')" >&2; exit 1; }

mkdir -p build/host demo/applets
javac -nowarn -d build/host host/AppletHost.java
# Compile demos for Java 8 bytecode, like real 2010-era applets.
javac -nowarn -Xlint:-options --release 8 -d demo/applets demo/src/*.java
( cd demo/applets && jar cf demo.jar DemoApplet*.class )
echo "built: build/host, demo/applets"
