#!/usr/bin/env python3
"""Recomputes the rows of the earlier runs from a new run and compares them.

Usage: compare_with_archive.py <new results folder> <archived raw folder> [SPL ...]

The earlier files identify a product by a position that is not the same product in every
file, so the rows are compared as multisets per software product line: for every product of
the earlier runs (papermap/earlier-products_<SPL>.csv) the new run must give the same total,
excluded and killed counts per operator and level, and the same quantiles of the killed
counts of the random suites. The excluded mutants are computed with the rule of the earlier
code: a mutant no suite kills among the three product-level suites, the family-level
all-states suite and the random suites of the three budgets.
"""
import csv, glob, gzip, math, os, sys
from collections import Counter, defaultdict

new, old = sys.argv[1], sys.argv[2]
wanted = sys.argv[3:]
OPS = ["TransitionMissing", "ActionExchange", "StateMissing", "TransitionDestinationExchange"]


def rows(path):
    opener = gzip.open if path.endswith(".gz") else open
    with opener(path, "rt", encoding="utf-8", newline="") as handle:
        reader = csv.reader(handle, delimiter=";")
        header = next(reader)
        for row in reader:
            yield dict(zip(header, row))


def ids(text):
    return frozenset(int(x) for x in text.split()) if text else frozenset()


failures = 0
for mapping in sorted(glob.glob(os.path.join(new, "papermap", "earlier-products_*.csv"))):
    spl = os.path.basename(mapping)[len("earlier-products_"):-4]
    if wanted and spl not in wanted:
        continue
    earlier = [r["Product"] for r in rows(mapping)]
    kills = defaultdict(dict)       # (product, operator) -> suite key -> killed ids
    totals = {}
    for path in sorted(glob.glob(os.path.join(new, "mutation", "kills_%s_shard*.csv.gz" % spl))):
        for r in rows(path):
            key = (r["Product"], r["Operator"])
            totals[key] = int(r["Mutants"])
            kills[key][(r["Suite"], r["Budget"], r["Seed"])] = ids(r["KilledMutants"])
    missing = sorted(set(earlier) - set(p for p, _ in totals))
    if missing:
        print("%s: %d earlier products are not in the new run, e.g. %s" % (spl, len(missing), missing[:3]))
        failures += 1
        continue
    new_cd, new_rb = Counter(), Counter()
    for product in earlier:
        for op in OPS:
            suites = kills[(product, op)]
            total = totals[(product, op)]
            union = set()
            for (suite, budget, seed), killed in suites.items():
                if suite in ("state", "transition", "pair", "family-allstates", "random"):
                    union |= killed
            excluded = total - len(union)
            for level in ("state", "transition", "pair"):
                new_cd[(level, op, total, excluded, len(suites[(level, "", "")]))] += 1
                counts = sorted(len(k) for (s, b, _), k in suites.items() if s == "random" and b == level)
                n = len(counts)
                new_rb[(level, op, total, excluded, counts[0], counts[max(0, math.floor(n * 0.25))],
                        counts[n // 2], counts[min(n - 1, math.ceil(n * 0.75) - 1)], counts[-1])] += 1
            family = suites.get(("family-allstates", "", ""))
            new_cd[("family-baseline", op, total, excluded, len(family) if family is not None else 0)] += 1
    old_cd, old_rb = Counter(), Counter()
    for r in rows(os.path.join(old, "rq2-coverage-directed.csv")):
        if r["SPL Name"] == spl:
            old_cd[(r["Coverage Type"], r["Operator"], int(r["Total Mutants"]), int(r["Equivalent Count"]),
                    int(r["Killed Count"]))] += 1
    for r in rows(os.path.join(old, "rq2-random-baseline.csv")):
        if r["SPL Name"] == spl:
            old_rb[(r["Coverage Budget Source"], r["Operator"], int(r["Total Mutants"]), int(r["Equivalent Count"]),
                    int(r["Killed Min"]), int(r["Killed P25"]), int(r["Killed Median"]), int(r["Killed P75"]),
                    int(r["Killed Max"]))] += 1
    for label, a, b in (("product-level and family-level rows", new_cd, old_cd), ("random rows", new_rb, old_rb)):
        same = a == b
        failures += 0 if same else 1
        print("%s: %s: %d rows, %s" % (spl, label, sum(b.values()),
                                       "identical" if same else "DIFFERENT (%d new rows without an earlier one)"
                                       % sum((a - b).values())))
        if not same:
            for k, v in list((a - b).items())[:4]:
                print("     new only   ", k, v)
            for k, v in list((b - a).items())[:4]:
                print("     earlier only", k, v)
print("ALL IDENTICAL" if failures == 0 else "%d DIFFERENCES" % failures)
sys.exit(1 if failures else 0)
