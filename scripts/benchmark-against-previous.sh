#!/usr/bin/env bash
#
# Benchmark this checkout against an earlier release on the same machine,
# then fail if a gating metric is more than THRESHOLD worse.
#
# GitHub-hosted runners differ in speed by more than the gate's threshold, so
# a stored baseline from another run can fail a release that did not get
# slower (v0.1.25.65). Alternating both versions on one runner removes that.
#
# Usage:  scripts/benchmark-against-previous.sh <output-dir>
#
# Writes <output-dir>/current.json, previous.json, one JSON per trial, and
# gate-summary.md. Exits 1 on a regression.
#
# Environment:
#   PREVIOUS_REF     release to compare with (default: the last release that
#                    passed the gate, from origin/benchmark-data)
#   CANDIDATE_TAG    release tag recorded in current.json (default: none)
#   THRESHOLD        allowed slowdown (default: 0.25)
#   BENCH_MVN_ARGS   extra Maven arguments, split on spaces
#   PYTHON           Python 3 command (default: python3)

set -euo pipefail

out_arg=${1:?usage: benchmark-against-previous.sh <output-dir>}
mkdir -p "$out_arg"
out=$(cd "$out_arg" && pwd)
root=$(git rev-parse --show-toplevel)
cd "$root"

python=${PYTHON:-python3}
threshold=${THRESHOLD:-0.25}
read -r -a extra_args <<< "${BENCH_MVN_ARGS:-}"

# Metrics that the previous release cannot report yet. List a metric here in
# the release that adds it, and remove it in the next one.
new_metrics=""

# Only releases that passed the gate are in the history. The newest git tag
# could be a release that failed it, which would hide the same slowdown.
previous_ref=${PREVIOUS_REF:-}
if [ -z "$previous_ref" ]; then
  previous_ref=$(git show origin/benchmark-data:benchmarks/history.jsonl \
    | "$python" -c '
import json, sys
tags = []
for line in sys.stdin:
    try:
        tag = json.loads(line).get("tag")
    except (ValueError, AttributeError):
        continue
    if tag and tag != sys.argv[1]:
        tags.append(tag)
print(tags[-1] if tags else "")' "${CANDIDATE_TAG:-}" | tr -d '\r')
fi
if [ -z "$previous_ref" ]; then
  echo "ERROR: no earlier release in the benchmark history; set PREVIOUS_REF." >&2
  exit 2
fi
if [ "$(git rev-parse "$previous_ref^{commit}")" = "$(git rev-parse HEAD)" ]; then
  echo "ERROR: $previous_ref is the commit under test; nothing to compare." >&2
  exit 2
fi
echo "Comparing $(git rev-parse --short HEAD) with $previous_ref"

previous_dir="$out/previous-source"
git worktree add --force --detach "$previous_dir" "$previous_ref"
trap 'git -C "$root" worktree remove --force "$previous_dir" || true' EXIT

# Distinct revisions, so the two builds cannot overwrite each other in the
# local Maven repository when both poms name the same version.
build() { # <source-dir> <revision>
  mvn -B -q install -DskipTests "-Drevision=$2" ${extra_args[@]+"${extra_args[@]}"} \
    --file "$1/cycles-protocol-service/pom.xml"
}
build "$previous_dir" 0.0.0-previous
build "$root" 0.0.0-candidate

trial() { # <previous|candidate> <number>
  local source_dir=$root label=${CANDIDATE_TAG:-} reports
  if [ "$1" = previous ]; then
    source_dir=$previous_dir
    label=$previous_ref
  fi
  reports="$source_dir/cycles-protocol-service/cycles-protocol-service-api/target/surefire-reports"
  rm -rf "$reports"
  echo "--- trial $2: $1 ---"
  mvn -B test -Pbenchmark "-Drevision=0.0.0-$1" ${extra_args[@]+"${extra_args[@]}"} \
    --file "$source_dir/cycles-protocol-service/pom.xml" \
    -pl cycles-protocol-service-api > "$out/trial$2-$1.log" 2>&1 || {
      tail -n 60 "$out/trial$2-$1.log" >&2
      return 1
    }
  # The candidate's parser reads both, so both records have the same shape. It
  # runs in the source directory because it records that checkout's commit.
  # Exit 3 means a metric is missing. Only the previous release may lack one,
  # and only if new_metrics lists it. Checked per trial, because the median
  # ignores missing values.
  local parsed=0 metric missing
  (cd "$source_dir" && "$python" "$root/scripts/parse-benchmarks.py" "$reports" \
    --trial-of "$2" --tag "$label") > "$out/trial$2-$1.json" || parsed=$?
  cat "$out/trial$2-$1.json"
  if [ "$parsed" -eq 3 ] && [ "$1" = previous ]; then
    missing=$("$python" -c '
import json, sys
print(" ".join(k for k, v in json.load(open(sys.argv[1])).items() if v is None))' \
      "$out/trial$2-$1.json" | tr -d '\r')
    for metric in $missing; do
      case " $new_metrics " in
        *" $metric "*) ;;
        *) echo "ERROR: $previous_ref did not report $metric" >&2; return 3 ;;
      esac
    done
  elif [ "$parsed" -ne 0 ]; then
    return "$parsed"
  fi
}

# Alternate, so a runner that speeds up or slows down affects both versions.
number=0
for version in previous candidate candidate previous previous candidate; do
  number=$((number + 1))
  trial "$version" "$number"
done

"$python" scripts/median-benchmarks.py "$out"/trial*-previous.json > "$out/previous.json"
"$python" scripts/median-benchmarks.py "$out"/trial*-candidate.json > "$out/current.json"

{
  echo "Baseline: \`$previous_ref\`, measured on this runner in alternating trials."
  echo
} > "$out/gate-summary.md"
status=0
"$python" scripts/check-regression.py release \
  --current "$out/current.json" \
  --baseline "$out/previous.json" \
  --new-metrics "$new_metrics" \
  --threshold "$threshold" >> "$out/gate-summary.md" || status=$?
cat "$out/gate-summary.md"
exit "$status"
