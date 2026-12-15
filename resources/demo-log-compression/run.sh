#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
# Spring Boot 4 / 本项目需要 JDK 17+；不修改用户默认 JDK。
if [[ -d /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ]]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
  export PATH="$JAVA_HOME/bin:$PATH"
fi
./mvnw -q -pl agent,mcp-server -am compile dependency:build-classpath \
  -DskipTests -Dspotless.skip=true -Dmdep.outputFile=target/log-demo-classpath.txt
classpath="$(cat agent/target/log-demo-classpath.txt):$(cat mcp-server/target/log-demo-classpath.txt)"
# 优先使用本次编译的 reactor 类，避免本地仓库旧 SNAPSHOT。
for module in framework infra-ai system rag agent mcp-server; do
  classpath="$module/target/classes:$classpath"
done
java -cp "$classpath" resources/demo-log-compression/McpLogCompressionDemo.java
python3 resources/demo-log-compression/prompt_and_fields.py
