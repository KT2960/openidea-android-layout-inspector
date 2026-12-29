#!/usr/bin/env bash
# Compiles bridge/src/ -> bridge/bridge.jar with a JDK 17+ javac/jar.
# Uses local Android Studio's compile-time proto jars when found; otherwise downloads
# just those official jars via RuntimeDownloader (SHA-256 verified) — Android Studio
# is not required to build this plugin.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
STUDIO_HOME="${1:-}"
if [ -z "$STUDIO_HOME" ]; then STUDIO_HOME="${OPENIDEA_STUDIO_HOME:-}"; fi
if [ -z "$STUDIO_HOME" ] && [ "${LI_BRIDGE_NO_STUDIO:-0}" != "1" ]; then
  for c in "/c/Program Files/Android/Android Studio" "/c/Program Files (x86)/Android/Android Studio" "/opt/android-studio" "/Applications/Android Studio.app/Contents"; do
    if [ -f "$c/plugins/android/lib/transport_java_proto.jar" ]; then STUDIO_HOME="$c"; break; fi
  done
fi

SEP=":"
case "$(uname -s 2>/dev/null || echo)" in MINGW*|MSYS*|CYGWIN*) SEP=";" ;; esac
JAVAC="javac"; JAR="jar"; JAVA="java"

if [ -n "$STUDIO_HOME" ] && [ -f "$STUDIO_HOME/plugins/android/lib/transport_java_proto.jar" ]; then
  if command -v cygpath >/dev/null 2>&1; then STUDIO_HOME="$(cygpath -m "$STUDIO_HOME")"; fi
  LIB_DIR="$STUDIO_HOME/plugins/android/lib"
  JBR="$STUDIO_HOME/jbr/bin"
  if [ -x "$JBR/javac.exe" ]; then JAVAC="$JBR/javac.exe"
  elif [ -x "$JBR/javac" ]; then JAVAC="$JBR/javac"; fi
  if [ -x "$JBR/jar.exe" ]; then JAR="$JBR/jar.exe"
  elif [ -x "$JBR/jar" ]; then JAR="$JBR/jar"; fi
else
  CACHE_DIR="${LI_BRIDGE_CACHE_DIR:-$here/build/compile-runtime}"
  rtdl_cls="$here/build/rtdl-classes"
  rtdl_src="$here/build/rtdl-src"
  rm -rf "$rtdl_cls" "$rtdl_src"
  mkdir -p "$rtdl_cls" "$rtdl_src"
  "$JAVAC" -encoding UTF-8 -d "$rtdl_cls" "$here/src/openidea/layoutinspector/bridge/RuntimeDownloader.java"
  cat > "$rtdl_src/FetchCompileRuntime.java" <<'EOF'
import java.nio.file.*;
import openidea.layoutinspector.bridge.RuntimeDownloader;
public class FetchCompileRuntime {
  public static void main(String[] args) throws Exception {
    Path b = RuntimeDownloader.bundleDir(Paths.get(args[0]));
    RuntimeDownloader.ensureCore(b, null);
    System.out.println(b.toString());
  }
}
EOF
  "$JAVAC" -encoding UTF-8 -cp "$rtdl_cls" -d "$rtdl_cls" "$rtdl_src/FetchCompileRuntime.java"
  BUNDLE_DIR=$("$JAVA" -cp "$rtdl_cls" FetchCompileRuntime "$CACHE_DIR" | tail -n 1)
  if command -v cygpath >/dev/null 2>&1; then BUNDLE_DIR="$(cygpath -m "$BUNDLE_DIR")"; fi
  LIB_DIR="$BUNDLE_DIR/lib"
fi

CP=""
for j in transport_java_proto.jar studio-proto.jar studio-grpc.jar layout_inspector_view_java_proto.jar perfetto-protos.jar; do
  jar_path="$LIB_DIR/$j"
  if [ ! -f "$jar_path" ]; then echo "Missing compile-time jar: $jar_path" >&2; exit 1; fi
  if [ -z "$CP" ]; then CP="$jar_path"; else CP="$CP$SEP$jar_path"; fi
done

out="$here/build/classes"
rm -rf "$out"
mkdir -p "$out"
mapfile -t SOURCES < <(find "$here/src" -name "*.java" | sort)
"$JAVAC" -encoding UTF-8 --release 17 -cp "$CP" -d "$out" "${SOURCES[@]}"
"$JAR" --create --file "$here/bridge.jar" -C "$out" .
echo "Built $here/bridge.jar ($(wc -c < "$here/bridge.jar") bytes)"
