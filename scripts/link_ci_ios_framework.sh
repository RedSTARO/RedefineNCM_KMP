#!/usr/bin/env bash
# Link the same optimized binaries as a release build. Keep a silent native compiler
# distinguishable from a hung worker without dumping process arguments or environment.
set -euo pipefail
case "${1:-}" in
  iosSimulatorArm64) task=:shared:linkReleaseFrameworkIosSimulatorArm64 ;;
  iosArm64)          task=:shared:linkReleaseFrameworkIosArm64 ;;
  *) echo 'Usage: link_ci_ios_framework.sh {iosSimulatorArm64|iosArm64}' >&2; exit 2 ;;
esac

# --no-daemon creates a fresh Gradle JVM. Only inspect that JVM, not any earlier
# one or the Kotlin compiler daemon used for other targets. Profiling is best effort.
gradle_pids() {
  "$JAVA_HOME/bin/jcmd" -l 2>/dev/null | awk '$2 == "org.gradle.launcher.daemon.bootstrap.GradleDaemon" {print $1}'
}
before=" $(gradle_pids | tr '\n' ' ' || :)"
sample_link() {
  local pid
  while sleep 120; do
    for pid in $(gradle_pids || :); do
      [[ "$before" != *" $pid "* ]] || continue
      printf '\n--- iOS release linker %s UTC ---\n' "$(date -u +%T)"
      ps -p "$pid" -o pid=,state=,pcpu=,rss=,time= || :
      sysctl -n vm.swapusage || :
      vm_stat | awk '/Pageouts|Swapouts|stored in compressor/' || :
      "$JAVA_HOME/bin/jstat" -gcutil "$pid" 2>/dev/null || :
      # Only emit a handful of compiler method names from runnable threads. Do not
      # expose unrelated stack traces, properties, command lines or environment values.
      "$JAVA_HOME/bin/jcmd" "$pid" Thread.print 2>/dev/null | awk '
        /^"/ { runnable=0; emitted=0 }
        /java.lang.Thread.State: RUNNABLE/ { runnable=1 }
        runnable && !emitted && $1 == "at" && $2 ~ /^(org\.jetbrains\.kotlin\.(backend|ir)|llvm\.)/ {
          method=$2; sub(/\(.*/, "", method); print "active compiler method: " method; emitted=1
        }' || :
    done
  done
}
sample_link &
monitor=$!
trap 'kill "$monitor" 2>/dev/null || :' EXIT

# -Xprofile-phases reports completed phases. The two verbose phases also mark entry
# into the LLVM pipelines; neither flag selects, removes, or replaces any pass.
./gradlew --no-daemon --max-workers=1 --console=plain \
  '-Pkotlin.native.linkArgs=-Xprofile-phases -Xverbose-phases=ModuleBitcodeOptimization,LTOBitcodeOptimization' \
  "$task"
