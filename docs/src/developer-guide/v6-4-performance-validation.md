# V6.4 P1 performance validation

Run this comparison manually after the focused correctness checks. It reuses the upstream runner and P1 settings from
`~/tmp/parquetry/performance-baseline-v63/` and does not alter either reference worktree.

```bash
export JAVA_HOME="$HOME/.sdkman/candidates/java/25.0.2-tem"
export PATH="$JAVA_HOME/bin:$PATH"
export P1="$HOME/tmp/parquetry/performance-baseline-v63"
export V64="/home/jmacchi/dev/tileverse/parquetry"
export OUT="$P1/results-v64-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$OUT"

cd "$V64"
./mvnw -ntp -Pbenchmarks -pl :parquetry-benchmarks -am -DskipTests package
cp internal/parquetry-benchmarks/target/benchmarks.jar "$OUT/v64.jar"
sha256sum "$P1/runners/upstream.jar" "$OUT/v64.jar" > "$OUT/checksums.txt"

benchmarks=(
  'CountBenchmark.(optimizedCount|readCountBaseline)'
  'DecodeBenchmark.decode'
  'FilterTierBenchmark.pointLookup'
  'JtsSpatialFilterBenchmark.query'
  'PagePruningBenchmark.filteredRead'
  'SpatialGateBenchmark.read'
  'SpatialPruningBenchmark.bboxIntersectsRead'
)

run_p1() {
  local label="$1" jar="$2" strategy="$3" benchmark
  local strategy_arg=()
  if [[ -n "$strategy" ]]; then
    strategy_arg=("-Dparquetry.benchmark.readStrategy=$strategy")
  fi
  for benchmark in "${benchmarks[@]}"; do
    local file
    file=$(printf '%s' "$benchmark" | tr '[:upper:].()|' '[:lower:]____')
    "$JAVA_HOME/bin/java" \
      --enable-preview --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow \
      -Xms1g -Xmx4g "${strategy_arg[@]}" -jar "$jar" "$benchmark" \
      -wi 2 -i 5 -w 2s -r 2s -f 1 -prof gc -rf json -rff "$OUT/$file-$label.json" \
      > "$OUT/$file-$label.log" 2>&1
  done
}

run_p1 upstream "$P1/runners/upstream.jar" ''
run_p1 v64-default "$OUT/v64.jar" SINGLE_PASS
run_p1 v64-staged "$OUT/v64.jar" STAGED
```

Compare primary time and `gc.alloc.rate.norm` per complete parameter tuple. Prioritize the three spatial benchmarks,
then accept the default strategy only after all P1 scenarios show no material, reproducible regression against
upstream. The staged arm is not expected to match upstream cost; it verifies the explicit V6.3 path under the same
fixtures.
