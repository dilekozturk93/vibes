#!/bin/bash
# ============================================================================
# Starts the experiments of the state-based study on every node of a list.
#
# USAGE: bash scripts/v3/setup_and_run.sh <ips file> [full|rehearsal]
# The ips file has one node per line (IP, optionally a comment). The first node is the
# timing node. Every node clones the pushed branch and must be at the commit of this
# working tree, which must itself be the pushed commit.
# MUTATION_PARALLEL and MUTATION_PARALLEL_DURING_FAMILY, if set, are passed on to the nodes.
# ============================================================================
set -u
IPS_FILE=${1:?file with one IP per line}
MODE=${2:-full}
BRANCH=v3-experiments
REPO=https://github.com/dilekozturk93/vibes.git
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
EXPECTED=$(git -C "$HERE" rev-parse "origin/$BRANCH" 2>/dev/null)
[ -n "$EXPECTED" ] || { echo "origin/$BRANCH not found; push the branch first"; exit 1; }
if [ "$(git -C "$HERE" rev-parse HEAD)" != "$EXPECTED" ] \
   || [ -n "$(git -C "$HERE" status --porcelain --untracked-files=no -- . ':(exclude)scripts/cloud/ips.txt')" ]; then
  echo "The working tree is not the pushed commit $EXPECTED of $BRANCH; commit and push first."; exit 1
fi
IPS=()
while IFS= read -r line || [ -n "$line" ]; do
  ip=$(echo "$line" | awk '{print $1}')
  case "$ip" in ''|'#'*) continue ;; esac
  IPS+=("$ip")
done < "$IPS_FILE"
[ "${#IPS[@]}" -ge 2 ] || { echo "At least two nodes are needed (one timing node, one mutation node)"; exit 1; }
echo "Starting ${#IPS[@]} nodes, mode $MODE, commit $EXPECTED"
for i in "${!IPS[@]}"; do
  ip=${IPS[$i]}
  echo "  node $i -> $ip"
  ssh -n -o StrictHostKeyChecking=accept-new -o ConnectTimeout=20 "root@$ip" "
    set -e
    export DEBIAN_FRONTEND=noninteractive
    command -v mvn >/dev/null && command -v git >/dev/null && java -version 2>&1 | grep -q 'version \"11' \
      || { apt-get update -y -qq && apt-get install -y -qq openjdk-11-jdk maven git >/dev/null; }
    update-alternatives --set java /usr/lib/jvm/java-11-openjdk-amd64/bin/java >/dev/null 2>&1 || true
    rm -rf /root/vibes
    git clone -q --branch $BRANCH $REPO /root/vibes
    cd /root/vibes
    [ \"\$(git rev-parse HEAD)\" = \"$EXPECTED\" ] || { echo 'wrong commit on the node'; exit 1; }
    MUTATION_PARALLEL=${MUTATION_PARALLEL:-} MUTATION_PARALLEL_DURING_FAMILY=${MUTATION_PARALLEL_DURING_FAMILY:-} \
      nohup bash scripts/v3/node_run.sh $i ${#IPS[@]} $MODE > /root/vibes_run.log 2>&1 &
    echo started
  " 2>&1 | tail -2 | sed 's/^/     /'
done
