#!/usr/bin/env bash
set -euo pipefail

# Resolve the distribution without changing the JVM's working directory.
stage="$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
classpath=''
while IFS= read -r entry || [[ -n "$entry" ]]; do
  if [[ -n "$entry" ]]; then
    classpath="${classpath:+$classpath:}$stage/$entry"
  fi
done < "$stage/bin/classpath"
if [[ -z "$classpath" || "$stage" == *:* ]]; then
  echo 'Hop needs a non-empty classpath and an installation path without colons.' >&2
  exit 1
fi
main_class=$(<"$stage/bin/main-class")

java_home="${HOP_JAVA_HOME:-${JAVA_HOME:-}}"
java="${java_home:+$java_home/bin/}java"
config="${HOP_CONFIG_FOLDER:-$stage/conf}"

# Match the reflective access granted by Hop 2.20's hop-run, without SWT or GUI flags.
jvm_options=(
  -Djava.awt.headless=true
  -DHOP_PLATFORM_RUNTIME=Run
  "-DHOP_PLATFORM_OS=$(uname -s)"
  -DHOP_AUTO_CREATE_CONFIG=Y
  "-DHOP_CONFIG_FOLDER=$config"
  "-DHOP_AUDIT_FOLDER=${HOP_AUDIT_FOLDER:-$stage/audit}"
  "-Dlog4j2.configurationFile=$config/log4j2.xml"
  "-DHOP_SHARED_JDBC_FOLDERS=${HOP_SHARED_JDBC_FOLDERS:-$stage/lib/jdbc}"
  "-DHOP_PLUGIN_BASE_FOLDERS=${HOP_PLUGIN_BASE_FOLDERS:-$stage/lib/plugins}"
  --add-opens=java.xml/jdk.xml.internal=ALL-UNNAMED
  --add-opens=java.base/java.lang=ALL-UNNAMED
  --add-opens=java.base/java.lang.invoke=ALL-UNNAMED
  --add-opens=java.base/java.lang.reflect=ALL-UNNAMED
  --add-opens=java.base/java.io=ALL-UNNAMED
  --add-opens=java.base/java.net=ALL-UNNAMED
  --add-opens=java.base/java.nio=ALL-UNNAMED
  --add-opens=java.base/java.util=ALL-UNNAMED
  --add-opens=java.base/java.util.concurrent=ALL-UNNAMED
  --add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED
  --add-opens=java.base/sun.nio.ch=ALL-UNNAMED
  --add-opens=java.base/sun.nio.cs=ALL-UNNAMED
  --add-opens=java.base/sun.security.action=ALL-UNNAMED
  --add-opens=java.base/sun.util.calendar=ALL-UNNAMED
  --add-opens=java.security.jgss/sun.security.krb5=ALL-UNNAMED
  --add-exports=java.base/sun.nio.ch=ALL-UNNAMED
)

# Like upstream, HOP_OPTIONS is a whitespace-separated list; never evaluate shell syntax in it.
if [[ -n "${HOP_OPTIONS:-}" ]]; then
  read -r -a extra_options <<< "$HOP_OPTIONS"
  jvm_options+=("${extra_options[@]}")
fi
exec "$java" "${jvm_options[@]}" -classpath "$classpath" "$main_class" "$@"
