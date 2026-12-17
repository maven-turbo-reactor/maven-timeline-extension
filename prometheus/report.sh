#!/usr/bin/env bash
# Reassembles a build report from Prometheus only (EXPERIMENTAL), e.g.
#   prometheus/report.sh --list
#   prometheus/report.sh [--build-id ID] [--url http://localhost:9090] [--out target/prometheus-report]
set -euo pipefail
cd "$(dirname "$0")/.."
if [ ! -d target/classes ] || [ ! -f target/runtime-classpath.txt ]; then
  ./mvnw -q compile dependency:build-classpath -Dmdep.includeScope=runtime -Dmdep.outputFile=target/runtime-classpath.txt
fi
exec java -cp "target/classes:$(cat target/runtime-classpath.txt)" \
  com.github.seregamorph.maven.timeline.PrometheusReportBuilder "$@"
