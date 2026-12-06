# Sourced by the lab scripts: resolve a JDK 25 (mise zulu-25) or refuse to run.
if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME}/bin/java" ]]; then
  JAVA_HOME="$(mise where java@zulu-25 2>/dev/null || true)"
fi
if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME}/bin/java" ]]; then
  echo "error: JDK 25 required (mise zulu-25); set JAVA_HOME" >&2
  exit 1
fi
if ! "${JAVA_HOME}/bin/java" -version 2>&1 | grep -q 'version "25'; then
  echo "error: JAVA_HOME is not JDK 25: $("${JAVA_HOME}/bin/java" -version 2>&1 | head -1)" >&2
  exit 1
fi
JAVA="${JAVA_HOME}/bin/java"
