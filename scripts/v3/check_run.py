#!/usr/bin/env python3
"""Checks a collected run of the state-based study.

Usage: check_run.py <collected folder> [--rehearsal] [--archive <archived raw folder>]

<collected folder> is the target of collect.sh (nodeNN/ and merged/). With --archive the
earlier variant is also compared with the archived rows of the earlier runs
(compare_with_archive.py); in a rehearsal only the first products of a line exist, so that
comparison is skipped.
"""
import csv, glob, gzip, os, subprocess, sys
from collections import Counter, defaultdict

root = sys.argv[1]
rehearsal = "--rehearsal" in sys.argv
archive = sys.argv[sys.argv.index("--archive") + 1] if "--archive" in sys.argv else None
SPLS = {"SVM": 12, "eMail": 24, "Elevator": 42, "BankAccountv2": 504, "StudentAttendanceSystem": 2664,
        "Syngovia": 219, "Tesla": 400, "HockertyShirts": 416}
failures = 0


def report(ok, text):
    global failures
    if not ok:
        failures += 1
    print(("ok    " if ok else "FAIL  ") + text)


def rows(path):
    opener = gzip.open if path.endswith(".gz") else open
    with opener(path, "rt", encoding="utf-8", newline="") as handle:
        reader = csv.reader(handle, delimiter=";")
        header = next(reader)
        for row in reader:
            yield dict(zip(header, row))


nodes = sorted(glob.glob(os.path.join(root, "node[0-9][0-9]")))
report(bool(nodes), "nodes collected: %d" % len(nodes))
done = [n for n in nodes if os.path.exists(os.path.join(n, "results-v3", "ALL_DONE"))]
report(len(done) == len(nodes), "nodes that reached the end: %d" % len(done))
jobs = failed_jobs = 0
commits, cpus = set(), Counter()
for node in nodes:
    for row in rows(os.path.join(node, "results-v3", "jobs.csv")):
        jobs += 1
        failed_jobs += row["exit"] != "0"
    info = open(os.path.join(node, "results-v3", "node_info.txt"), encoding="utf-8").read()
    for line in info.splitlines():
        if "commit" in line and line.startswith("node:"):
            commits.add(line.split("commit")[1].strip())
        if line.startswith("Model name"):
            cpus[line.split(":", 1)[1].strip()] += 1
report(failed_jobs == 0, "jobs: %d, with a process that failed: %d" % (jobs, failed_jobs))
report(len(commits) == 1, "commit of the nodes: %s" % sorted(commits))
print("      processors: %s" % dict(cpus))

for variant in ("corrected", "earlier"):
    merged = os.path.join(root, "merged", variant)
    print("--- %s" % variant)
    # one row per Java process
    bad = 0
    encodings = Counter()
    for path in glob.glob(os.path.join(merged, "jvm", "*", "jvm_*.csv")):
        for row in rows(path):
            bad += row["FailedProducts"] != "0"
            encodings[row["Encoding"]] += 1
    report(bad == 0, "Java processes with a failed product: %d" % bad)
    report(set(encodings) == {"UTF-8"}, "encoding of the Java processes: %s" % dict(encodings))
    # the family-level suites are the same on every node
    sums = defaultdict(set)
    for node in nodes:
        path = os.path.join(node, "results-v3", variant, "family_suites.sha256")
        if os.path.exists(path):
            for line in open(path, encoding="utf-8"):
                digest, name = line.split()
                sums[name].add(digest)
    different = sorted(name for name, digests in sums.items() if len(digests) > 1)
    report(not different, "family-level suite files: %d, different between nodes: %d %s"
           % (len(sums), len(different), different[:3]))
    terminations = defaultdict(set)
    for node in nodes:
        for path in glob.glob(os.path.join(node, "results-v3", variant, "family", "family_*.csv")):
            for row in rows(path):
                if row["RunID"] == "1":
                    terminations[(row["SPL"], row["Generator"], row["Seed"])].add(
                        (row["TestCases"], row["Steps"], row["Termination"]))
    uneven = [key for key, values in terminations.items() if len(values) > 1]
    report(not uneven, "family-level generations with another outcome on another node: %d %s"
           % (len(uneven), uneven[:3]))
    outcome = Counter()
    for (spl, generator, seed), values in terminations.items():
        termination = sorted(values)[0][2]
        outcome[(spl, generator, termination.split(":")[0][:40])] += 1
    for key in sorted(outcome):
        print("      %s %s: %s x %d" % (key[0], key[1], key[2], outcome[key]))
    invalid = 0
    checked = 0
    for path in glob.glob(os.path.join(merged, "family", "family-check_*.csv")):
        for row in rows(path):
            checked += int(row["TestCases"])
            invalid += int(row["NotFromInitialToInitial"]) + int(row["NotValidForAnyProduct"])
    report(checked > 0 and invalid == 0, "family-level test cases checked: %d, not valid: %d" % (checked, invalid))
    # mutation: every product once, every suite of a product once
    for spl, expected in SPLS.items():
        products = Counter()
        keys = Counter()
        refused = 0
        unscored = 0
        for path in glob.glob(os.path.join(merged, "mutation", "suites_%s_shard*.csv.gz" % spl)):
            for row in rows(path):
                keys[(row["Product"], row["Suite"], row["Budget"], row["Seed"])] += 1
                if row["Suite"] == "state":
                    products[row["Product"]] += 1
                if "not reached" in row["BudgetStepsOrOutcome"]:
                    unscored += 1
                elif not row["Suite"].startswith("family") and row["TestCases"] != row["CompletedTestCases"]:
                    refused += 1
        repeated = sum(1 for value in keys.values() if value > 1)
        per_product = Counter(key[0] for key in keys)
        sizes = set(per_product.values())
        complete = rehearsal or len(products) == expected
        report(complete and repeated == 0 and len(sizes) <= 1 and refused == 0,
               "%s: products %d (list %d), suites per product %s, repeated rows %d, suites with a refused "
               "test case %d, random suites that did not reach the coverage within the bound %d"
               % (spl, len(products), expected, sorted(sizes), repeated, refused, unscored))
    if variant == "corrected":
        for task, pattern in (("RQ1", "rq1/rq1_*_run*_shard*.csv"), ("pipeline", "pipeline/pipeline_*.csv"),
                              ("random to coverage", "randomcoverage/random-coverage_*.csv.gz")):
            files = glob.glob(os.path.join(merged, pattern))
            report(bool(files), "%s: files %d" % (task, len(files)))
        below = incomplete = count = 0
        for path in glob.glob(os.path.join(merged, "rq1", "rq1_*_run1_shard*.csv")):
            for row in rows(path):
                count += 1
                column = {"state": "StateCoverage(%)", "transition": "TransitionCoverage(%)",
                          "pair": "PairCoverage(%)"}[row["Level"]]
                below += float(row[column]) < 100.0
                incomplete += row["TestCases"] != row["CompletedTestCases"]
        report(count > 0 and below == 0 and incomplete == 0,
               "RQ1 rows of run 1: %d, below 100%% at their level: %d, with a refused test case: %d"
               % (count, below, incomplete))
    if variant == "earlier" and archive and not rehearsal:
        script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "compare_with_archive.py")
        result = subprocess.run([sys.executable, script, merged, archive], capture_output=True, text=True)
        print("      " + result.stdout.strip().replace("\n", "\n      "))
        report(result.returncode == 0, "earlier tables reproduced from this run")

print("ALL CHECKS PASSED" if failures == 0 else "%d CHECKS FAILED" % failures)
sys.exit(1 if failures else 0)
