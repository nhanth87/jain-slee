#!/usr/bin/env bash
# Digicom-ET directory dist — NEVER a WAR.
#
#   dist/<app>/
#     run.sh
#     <app>.jar                 # Spring Boot executable jar
#     lib/                      # runtime deps (ops visibility)
#     html/                     # UI ONLY — *.html *.js *.css (no jars)
#     configs/                  # application.properties sample, …
#     logs/
#
# UI source: repo html/ → dist/.../html/
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EXAMPLE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
cd "${EXAMPLE_DIR}"

ARTIFACT_ID="example-spring-helloworld-web"
VERSION="1.0.0-SNAPSHOT"
APP_NAME="${APP_NAME:-helloworld-web-jainslee}"
DIST_ROOT="${DIST_ROOT:-${EXAMPLE_DIR}/dist}"
DIST_DIR="${DIST_ROOT}/${APP_NAME}"
PACKAGED_JAR="target/${ARTIFACT_ID}-${VERSION}.jar"

# JDK 25 only
if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME}/bin/java" ]]; then
  for cand in \
    "${HOME}/.local/share/mise/installs/java/zulu-25.34.17.0" \
    "${HOME}/.local/share/mise/installs/java/zulu-25" \
    "${HOME}/.local/share/mise/installs/java/25"; do
    if [[ -x "${cand}/bin/java" ]]; then
      export JAVA_HOME="${cand}"
      break
    fi
  done
fi
if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME}/bin/java" ]]; then
  echo "error: JDK 25 required. Set JAVA_HOME to zulu-25 (mise)." >&2
  exit 1
fi
export PATH="${JAVA_HOME}/bin:${PATH}"

if [[ ! -d html ]]; then
  echo "error: missing html/ (UI source — *.html *.js *.css)" >&2
  exit 1
fi

echo "Packaging Spring Boot executable jar …"
mvn -B -ntp package -DskipTests

if [[ ! -f "${PACKAGED_JAR}" ]]; then
  echo "error: missing ${PACKAGED_JAR} after mvn package" >&2
  exit 1
fi

echo "Copying runtime dependencies to target/lib/ …"
mvn -B -ntp dependency:copy-dependencies \
  -DincludeScope=runtime \
  -DoutputDirectory=target/lib \
  -DoverWriteReleases=false \
  -DoverWriteSnapshots=true

rm -rf "${DIST_DIR}"
mkdir -p "${DIST_DIR}/lib" "${DIST_DIR}/html" "${DIST_DIR}/configs" "${DIST_DIR}/logs"
cp -a target/lib/. "${DIST_DIR}/lib/"
cp -a "${PACKAGED_JAR}" "${DIST_DIR}/${APP_NAME}.jar"
cp -a html/. "${DIST_DIR}/html/"

if [[ -f src/main/resources/application.properties ]]; then
  cp -a src/main/resources/application.properties "${DIST_DIR}/configs/application.properties"
fi
if [[ -f src/main/resources/log4j2.xml ]]; then
  cp -a src/main/resources/log4j2.xml "${DIST_DIR}/configs/log4j2.xml"
fi

if find "${DIST_DIR}/html" -name '*.jar' | grep -q .; then
  echo "error: jars under html/ — UI must be HTML/CSS/JS only" >&2
  exit 1
fi

cat > "${DIST_DIR}/run.sh" <<EOF
#!/usr/bin/env bash
# Launch ${APP_NAME} from directory dist (UI = html/).
set -euo pipefail
ROOT="\$(cd "\$(dirname "\${BASH_SOURCE[0]}")" && pwd)"
cd "\${ROOT}"

if [[ -z "\${JAVA_HOME:-}" || ! -x "\${JAVA_HOME}/bin/java" ]]; then
  for cand in \\
    "\${HOME}/.local/share/mise/installs/java/zulu-25.34.17.0" \\
    "\${HOME}/.local/share/mise/installs/java/zulu-25" \\
    "\${HOME}/.local/share/mise/installs/java/25"; do
    if [[ -x "\${cand}/bin/java" ]]; then
      export JAVA_HOME="\${cand}"
      break
    fi
  done
fi
if [[ -z "\${JAVA_HOME:-}" || ! -x "\${JAVA_HOME}/bin/java" ]]; then
  echo "error: JDK 25 required" >&2
  exit 1
fi

mkdir -p logs
echo "JAVA_HOME=\${JAVA_HOME}"
echo "  UI     http://localhost:8080/   (from \${ROOT}/html/)"
echo "  health http://localhost:8080/health"
echo "  RA     http://localhost:8081/"
echo
exec "\${JAVA_HOME}/bin/java" \\
  \${JAVA_OPTS:-} \\
  -Dhello.html.dir="\${ROOT}/html" \\
  -jar "${APP_NAME}.jar" \\
  "\$@"
EOF
chmod +x "${DIST_DIR}/run.sh"

LIB_COUNT="$(find "${DIST_DIR}/lib" -name '*.jar' | wc -l | tr -d ' ')"
echo
echo "Distribution ready (directory layout — not WAR):"
echo "  ${DIST_DIR}/"
echo "  ├── run.sh"
echo "  ├── ${APP_NAME}.jar"
echo "  ├── html/     (UI only)"
echo "  ├── configs/"
echo "  ├── logs/"
echo "  └── lib/      (${LIB_COUNT} jars)"
echo
echo "Run:  ${DIST_DIR}/run.sh"
