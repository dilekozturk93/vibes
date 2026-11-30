#!/bin/bash
# ============================================================================
# The experiments of the state-based study on one node of the cluster.
#
# USAGE: scripts/v3/node_run.sh <NODE_INDEX> <NODES> <MODE>
#   NODE_INDEX  0 .. NODES-1. Node 0 is the timing node; the others run the mutation jobs.
#   MODE        full | rehearsal
#
# Every node first generates the family-level suites (they are deterministic; the check
# script compares them across the nodes). The timing node then measures, with at most
# eight processes at a time: the family-level generation again (repetitions), the cost of
# the product-level and random suites (RQ1), the pipeline as one block, and the random
# suites grown to coverage. The other nodes run every suite against every mutant, the
# products of each line cut into jobs that are dealt to the nodes in turn; these jobs are
# not timed and fill the node.
#
# Two variants of the study are run (see V3Runner): "corrected" for the thesis and "earlier"
# for the reproduction of the earlier tables. The timing tasks run in "corrected" only.
# ============================================================================
set -u
NODE=${1:?node index}
NODES=${2:?number of nodes}
MODE=${3:-full}
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
ROOT=$(pwd)
export LC_ALL=C.UTF-8 LANG=C.UTF-8
export GIT_COMMIT=$(git rev-parse HEAD)

if [ "$MODE" = "rehearsal" ]; then
  SEEDS=3; FAMILY_SEEDS=2; RUNS=2; FAMILY_MINUTES=5; UNTIL_SEEDS=3; REHEARSAL_PRODUCTS=4
else
  SEEDS=100; FAMILY_SEEDS=99; RUNS=11; FAMILY_MINUTES=120; UNTIL_SEEDS=100; REHEARSAL_PRODUCTS=0
fi
SPLS="SVM eMail Elevator BankAccountv2 StudentAttendanceSystem Syngovia Tesla HockertyShirts"
VARIANTS="corrected earlier"
# Mutation processes that run side by side. The nodes have 62 GB of memory and no swap, a
# mutation process may take a heap of 2 GB and a family-level generation one of 5 GB, so
# fewer mutation processes run while family-level generations are still at work.
MUTATION_PARALLEL=${MUTATION_PARALLEL:-24}
MUTATION_PARALLEL_DURING_FAMILY=${MUTATION_PARALLEL_DURING_FAMILY:-14}
TIMING_PARALLEL=8

RESULTS=$ROOT/results-v3
LOGS=$RESULTS/logs
if [ -d "$RESULTS" ]; then mv "$RESULTS" "$ROOT/results-v3-before-$(date +%Y%m%d_%H%M%S)"; fi
mkdir -p "$LOGS"
JOBS=$RESULTS/jobs.csv
echo "phase;job;start;end;seconds;exit" > "$JOBS"

{
  echo "node: $NODE of $NODES, mode $MODE, commit $GIT_COMMIT"
  echo "time: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "host: $(hostname)"; lscpu 2>/dev/null | grep -E "Model name|^CPU\(s\)"; free -g 2>/dev/null | head -2
  java -version 2>&1; locale 2>/dev/null | head -2
  echo "changed files: $(git status --porcelain --untracked-files=no | wc -l)"
  echo "mutation processes side by side: $MUTATION_PARALLEL_DURING_FAMILY while a family-level generation runs, $MUTATION_PARALLEL afterwards"
} > "$RESULTS/node_info.txt"

echo "Building..."
mvn -q -o -pl vibes-testgeneration -am install -DskipTests > "$LOGS/build.log" 2>&1 \
  || mvn -q -pl vibes-testgeneration -am install -DskipTests >> "$LOGS/build.log" 2>&1 \
  || { echo "BUILD FAILED, see $LOGS/build.log"; exit 1; }
mvn -q -pl vibes-testgeneration dependency:build-classpath -Dmdep.outputFile="$RESULTS/classpath.txt" >> "$LOGS/build.log" 2>&1 \
  || { echo "CLASSPATH FAILED"; exit 1; }
CP="vibes-testgeneration/target/classes:$(cat "$RESULTS/classpath.txt")"
JAVA_FLAGS="-XX:+UseG1GC -XX:ActiveProcessorCount=1 -Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8"
RUNNER="be.vibes.testgeneration.experiment.v3.V3Runner"

# run_job <phase> <job name> <heap> <task> <SPL> [VAR=value ...]   (one Java process)
run_job() {
  local phase=$1 job=$2 heap=$3 task=$4 spl=$5; shift 5
  local start=$(date +%s)
  env "$@" java -Xmx"$heap" $JAVA_FLAGS -cp "$CP" $RUNNER "$task" "$spl" > "$LOGS/$job.log" 2>&1
  local code=$?
  local end=$(date +%s)
  echo "$phase;$job;$start;$end;$((end - start));$code" >> "$JOBS"
}
export -f run_job
export JOBS LOGS CP JAVA_FLAGS RUNNER

# wait until fewer than <n> background jobs of this shell run
throttle() { while [ "$(jobs -rp | wc -l)" -ge "$1" ]; do sleep 1; done; }

products_of() {   # <SPL> -> number of products in its list
  case $1 in
    SVM) f=SodaVendingMachine/configs/SVM;; eMail) f=eMail/configs/eM;; Elevator) f=Elevator/configs/El;;
    BankAccountv2) f=BankAccountv2/configs/BAv2;; StudentAttendanceSystem) f=StudentAttendanceSystem/configs/SAS;;
    Syngovia) f=Syngovia/configs/Svia;; Tesla) f=Tesla/configs/Te;; HockertyShirts) f=HockertyShirts/configs/HS;;
  esac
  grep -c '^P' "vibes-testgeneration/src/main/resources/cases/${f}_products.txt"
}

# ------------------------------------------------------------ family suites ---
# One process per line, variant and generator; all-actions first for a line because the
# random suites of the same seed take their budget from it, all-states first because the
# two other random budgets take theirs from it.
family_line() {   # <variant> <SPL>
  local variant=$1 spl=$2 out=$RESULTS/$variant
  local common="OUT_DIR=$out FAMILY_DIR=$out/family FEATURE_MODEL=$variant FAMILY_TIMEOUT_MINUTES=$FAMILY_MINUTES SEED_FIRST=0 SEED_LAST=$FAMILY_SEEDS runID=1"
  if [ "$NODE" -eq 0 ]; then
    # On the timing node the all-states generation of a line runs before its other
    # generators, so that at most one process per line and variant runs while it is timed.
    run_job family "family_${variant}_${spl}_allstates" 5g family "$spl" $common FAMILY_GENERATOR=allstates
  else
    run_job family "family_${variant}_${spl}_allstates" 5g family "$spl" $common FAMILY_GENERATOR=allstates &
  fi
  run_job family "family_${variant}_${spl}_allactions" 5g family "$spl" $common FAMILY_GENERATOR=allactions
  run_job family "family_${variant}_${spl}_random-like-allactions" 5g family "$spl" $common FAMILY_GENERATOR=random-like-allactions
  wait
  run_job family "family_${variant}_${spl}_random-cases" 5g family "$spl" $common FAMILY_GENERATOR=random-cases
  run_job family "family_${variant}_${spl}_random-actions" 5g family "$spl" $common FAMILY_GENERATOR=random-actions
  run_job family "familycheck_${variant}_${spl}" 5g familycheck "$spl" $common
  touch "$out/family/DONE_$spl"
}

echo "Family-level suites..."
for variant in $VARIANTS; do
  mkdir -p "$RESULTS/$variant/family"
  for spl in $SPLS; do
    family_line "$variant" "$spl" > "$LOGS/family_${variant}_${spl}.driver.log" 2>&1 &
  done
done

if [ "$NODE" -eq 0 ]; then
  # ------------------------------------------------------------ timing node ---
  # The family-level generation above runs at most two processes per line and variant
  # (16 lines-variants, 32 processors). The measurements below wait for it to end, so that
  # they run with at most TIMING_PARALLEL processes on the node.
  wait
  out=$RESULTS/corrected
  common="OUT_DIR=$out FAMILY_DIR=$out/family FEATURE_MODEL=corrected SEEDS=$SEEDS"
  echo "Family-level generation, repetitions..."
  for run in $(seq 2 "$RUNS"); do
    for spl in $SPLS; do
      # Repeated only where the first generation ended within five minutes.
      first=$(awk -F';' '$2=="allstates" && $4==1 {print ($10 < 300000 && $12=="completed") ? "yes" : "no"}' "$out/family/family_${spl}_allstates_run1.csv" | head -1)
      [ "$first" = "yes" ] || continue
      throttle $TIMING_PARALLEL
      run_job family-timing "familytime_${spl}_allstates_run$run" 5g family "$spl" $common FAMILY_GENERATOR=allstates runID=$run FAMILY_TIMEOUT_MINUTES=$FAMILY_MINUTES &
    done
    wait
  done
  echo "RQ1..."
  for spl in $SPLS; do
    throttle $TIMING_PARALLEL
    ( run_job rq1 "rq1_${spl}_warm" 5g rq1 "$spl" $common runID=0 WARM_REPEATS=3 SHARD=00
      for run in $(seq 1 "$RUNS"); do
        run_job rq1 "rq1_${spl}_run$run" 5g rq1 "$spl" $common runID=$run SHARD=00
      done
      for run in $(seq 1 "$RUNS"); do
        run_job pipeline "pipeline_${spl}_run$run" 5g pipeline "$spl" $common runID=$run WARM_REPEATS=2 SHARD=run$run
      done ) &
  done
  wait
  echo "Random suites grown to coverage..."
  for spl in $SPLS; do
    n=$(products_of "$spl"); [ "$REHEARSAL_PRODUCTS" -gt 0 ] && n=$REHEARSAL_PRODUCTS
    chunk=$(( (n + TIMING_PARALLEL - 1) / TIMING_PARALLEL ))
    shard=0
    for first in $(seq 1 "$chunk" "$n"); do
      last=$(( first + chunk - 1 )); [ "$last" -gt "$n" ] && last=$n
      throttle $TIMING_PARALLEL
      run_job randomcoverage "randomcoverage_${spl}_$(printf '%02d' $shard)" 5g randomcoverage "$spl" $common \
        FIRST_PRODUCT=$first LAST_PRODUCT=$last SHARD=$(printf '%02d' $shard) REPEATS=$RUNS &
      shard=$((shard + 1))
    done
  done
  wait
else
  # ---------------------------------------------------------- mutation nodes ---
  # The jobs of all nodes are listed in one fixed order and dealt to the mutation nodes in
  # turn; a line's jobs start when its family-level suites are complete on this node.
  chunk_of() { case $1 in Syngovia) echo 1;; HockertyShirts|Tesla) echo 8;; BankAccountv2) echo 21;; StudentAttendanceSystem) echo 40;; *) echo 1000;; esac; }
  index=0
  mine=$RESULTS/mutation_jobs.txt
  : > "$mine"
  for variant in $VARIANTS; do
    for spl in Syngovia HockertyShirts Tesla StudentAttendanceSystem BankAccountv2 Elevator eMail SVM; do
      n=$(products_of "$spl"); [ "$REHEARSAL_PRODUCTS" -gt 0 ] && n=$REHEARSAL_PRODUCTS
      chunk=$(chunk_of "$spl")
      for first in $(seq 1 "$chunk" "$n"); do
        last=$(( first + chunk - 1 )); [ "$last" -gt "$n" ] && last=$n
        if [ $(( index % (NODES - 1) + 1 )) -eq "$NODE" ]; then
          echo "$variant $spl $first $last" >> "$mine"
        fi
        index=$((index + 1))
      done
    done
  done
  echo "Mutation: $(wc -l < "$mine") jobs of $index on this node..."
  # A job starts when the family-level suites of its line are complete on this node and
  # fewer than MUTATION_PARALLEL mutation processes run.
  pending=$RESULTS/mutation_pending.txt
  cp "$mine" "$pending"
  while [ -s "$pending" ]; do
    : > "$pending.next"
    while read -r variant spl first last; do
      out=$RESULTS/$variant
      limit=$MUTATION_PARALLEL
      if pgrep -f "$RUNNER family" > /dev/null; then limit=$MUTATION_PARALLEL_DURING_FAMILY; fi
      if [ -f "$out/family/DONE_$spl" ] && [ "$(pgrep -f "$RUNNER mutation" | wc -l)" -lt "$limit" ]; then
        shard=$(printf 'p%05d' "$first")
        run_job mutation "mutation_${variant}_${spl}_$shard" 2g mutation "$spl" OUT_DIR=$out FAMILY_DIR=$out/family \
          FEATURE_MODEL=$variant SEEDS=$SEEDS UNTIL_SEEDS=$UNTIL_SEEDS FIRST_PRODUCT=$first LAST_PRODUCT=$last SHARD=$shard &
        sleep 1
      else
        echo "$variant $spl $first $last" >> "$pending.next"
      fi
    done < "$pending"
    mv "$pending.next" "$pending"
    sleep 5
  done
  wait
fi

for variant in $VARIANTS; do
  ( cd "$RESULTS/$variant/family" && { sha256sum *.suite 2>/dev/null || shasum -a 256 *.suite; } > "$RESULTS/$variant/family_suites.sha256" 2>/dev/null )
  run_job papermap "papermap_${variant}" 2g papermap SVM OUT_DIR=$RESULTS/$variant FEATURE_MODEL=$variant
  for spl in eMail Elevator BankAccountv2 StudentAttendanceSystem Syngovia Tesla HockertyShirts; do
    run_job papermap "papermap_${variant}_$spl" 2g papermap "$spl" OUT_DIR=$RESULTS/$variant FEATURE_MODEL=$variant
  done
done
echo "finished: $(date -u +%Y-%m-%dT%H:%M:%SZ)" >> "$RESULTS/node_info.txt"
touch "$RESULTS/ALL_DONE"
echo "ALL DONE"
