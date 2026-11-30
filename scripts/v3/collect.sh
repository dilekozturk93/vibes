#!/bin/bash
# ============================================================================
# Downloads the results of every node of a list and merges them.
#
# USAGE: bash scripts/v3/collect.sh <ips file> <target folder>
# <target>/nodeNN/ holds the results of node NN as they were on the node;
# <target>/merged/<variant>/ holds the records of all nodes together (the file names of
# different nodes do not collide) and the family-level suites of node 00.
# A node that has not finished is reported and left alone.
# ============================================================================
set -u
IPS_FILE=${1:?file with one IP per line}
TARGET=${2:?target folder}
mkdir -p "$TARGET/merged"
index=0
while IFS= read -r line || [ -n "$line" ]; do
  ip=$(echo "$line" | awk '{print $1}')
  case "$ip" in ''|'#'*) continue ;; esac
  node="node$(printf '%02d' "$index")"; index=$((index + 1))
  if ! ssh -n -o ConnectTimeout=20 "root@$ip" "test -f /root/vibes/results-v3/ALL_DONE"; then
    echo "== $node ($ip) NOT FINISHED: $(ssh -n "root@$ip" "tail -n 1 /root/vibes/results-v3/jobs.csv 2>/dev/null")"
    continue
  fi
  size=$(ssh -n "root@$ip" "cd /root/vibes && tar czf /root/vibes_$node.tgz results-v3 /root/vibes_run.log 2>/dev/null; stat -c %s /root/vibes_$node.tgz")
  free_kb=$(df -k "$TARGET" | awk 'NR==2{print $4}')
  if [ "$free_kb" -lt $(( size * 8 / 1024 )) ]; then
    echo "== $node ($ip) NOT DOWNLOADED: $(( size / 1048576 )) MB packed, $(( free_kb / 1048576 )) GB free here"
    continue
  fi
  mkdir -p "$TARGET/$node"
  scp -q "root@$ip:/root/vibes_$node.tgz" "$TARGET/$node/" && tar xzf "$TARGET/$node/vibes_$node.tgz" -C "$TARGET/$node" 2>/dev/null
  echo "== $node ($ip) downloaded, $(( size / 1048576 )) MB packed"
  for variant in corrected earlier; do
    source="$TARGET/$node/results-v3/$variant"
    [ -d "$source" ] || continue
    for part in mutation rq1 pipeline randomcoverage papermap; do
      [ -d "$source/$part" ] || continue
      mkdir -p "$TARGET/merged/$variant/$part"
      cp -n "$source/$part"/* "$TARGET/merged/$variant/$part/"
    done
    mkdir -p "$TARGET/merged/$variant/family"
    if [ "$node" = "node00" ]; then cp -n "$source/family"/* "$TARGET/merged/$variant/family/" 2>/dev/null; fi
    if [ -d "$source/jvm" ]; then
      mkdir -p "$TARGET/merged/$variant/jvm/$node"
      cp -n "$source/jvm"/* "$TARGET/merged/$variant/jvm/$node/"
    fi
  done
done < "$IPS_FILE"
echo "Results in $TARGET"
