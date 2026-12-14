#!/usr/bin/env python3
"""Roots and cascades of the @Nullable map.

Reads results/<label>/{nullable,facts,edges,writes}.tsv (NullFix with provenance) and answers,
for every nullable declaration that carries a ROOT fact (a null literal, a null check, a field
the constructor leaves null, a value from outside the source), how many declarations stop being
explained if that declaration's root facts go away: its CASCADE. A declaration is explained when
it has a root fact or an edge from an explained one (the least fixed point the inference reaches).

Writes results/<label>/roots.tsv (one row per rooted declaration, by family, cascade first) and
prints the families. Usage: cascade.py <results dir>
"""

import collections
import re
import sys
from pathlib import Path


def base_kind(k):
    return k[:-2] if k.endswith("<>") else k


def base_descr(d):
    return re.sub(r"(\[\]|<\d+>)+$", "", d)


# Families an edit that keeps behaviour can remove; the rest are genuine nulls.
REMOVABLE = {
    "check-only",
    "check-shared-only",
    "check-mixed",
    "uninit:two-phase",
    "uninit:some-constructors",
    "uninit:written-later",
    "uninit+check",
}


# Facts a behaviour-keeping edit can take; a feeder sample shows another one first.
SOFT_FACTS = {"check", "check-shared", "uninit"}


def rows(path):
    with open(path, encoding="utf-8") as f:
        next(f)
        for line in f:
            yield line.rstrip("\n").split("\t")


def main():
    out = Path(sys.argv[1])
    # --levels (THIS tool's option): one node per position (`x`, `x[]`, `x<0>`), for a run made with NULLFIX_LEVELS.
    levels = "--levels" in sys.argv[2:]
    nodes = {}
    for r in rows(out / "nullable.tsv"):
        _round, kind, decl, file = r[0], r[1], r[2], r[3]
        n = (file, base_kind(kind), decl if levels else base_descr(decl))
        nodes.setdefault(n, int(_round))
    index = {n: i for i, n in enumerate(nodes)}
    names = list(nodes)

    roots = collections.defaultdict(list)  # node id -> [(fact, site)]
    stray_facts = 0
    for r in rows(out / "facts.tsv"):
        n = (r[1], r[2], r[3])
        if n not in index:
            stray_facts += 1
            continue
        roots[index[n]].append((r[4], r[5]))

    succ = collections.defaultdict(set)
    pred = collections.defaultdict(set)
    for r in rows(out / "edges.tsv"):
        s, t = (r[0], r[1], r[2]), (r[3], r[4], r[5])
        if s in index and t in index and s != t:
            succ[index[s]].add(index[t])
            pred[index[t]].add(index[s])

    writes = collections.defaultdict(list)
    for r in rows(out / "writes.tsv"):
        n = (r[0], r[1], r[2])
        if n in index:
            writes[index[n]].append((r[3], r[4], r[5], r[6]))

    def explained(removed):
        seen = set()
        todo = [i for i in roots if i not in removed]
        seen.update(todo)
        while todo:
            i = todo.pop()
            for j in succ[i]:
                if j not in seen:
                    seen.add(j)
                    todo.append(j)
        return seen

    full = explained(set())
    unexplained = [i for i in range(len(names)) if i not in full]

    def family(i):
        kinds = {f for f, _ in roots[i]}
        if kinds == {"uninit"}:
            ws = writes[i]
            if not ws:
                return "uninit:never-written"
            if any(v == "null" for _, _, _, v in ws):
                return "uninit:null-written"
            where = {w_[2] for w_ in ws}
            if where <= {"constructor", "initializer"}:
                return "uninit:some-constructors"
            if where <= {"constructor", "initializer", "after-new"}:
                return "uninit:two-phase"
            return "uninit:written-later"
        if kinds == {"check"}:
            return "check-only"
        if kinds == {"check-shared"}:
            return "check-shared-only"
        if kinds == {"check", "check-shared"}:
            return "check-mixed"
        if kinds <= {"uninit", "check", "check-shared"}:
            return "uninit+check"
        if "element" in kinds and kinds <= {
            "element",
            "uninit",
            "check",
            "check-shared",
        }:
            return "element"
        if "null" in kinds:
            n = sum(1 for f, _ in roots[i] if f == "null")
            return "null:one-site" if n == 1 and kinds == {"null"} else "null"
        if kinds & {"override-legacy"}:
            return "jdk-override"
        if kinds & {"potential", "type"}:
            return "outside-value"
        return "other:" + ",".join(sorted(kinds))

    # A removable root (an edit that keeps behaviour can take it) is FED when the roots no such edit
    # can take explain its declaration anyway: removing its own facts removes nothing, unless the edit
    # also cuts the edge that feeds it (NULL-6's LongLiteral.reducedForm: the constructor stopped
    # storing its nullable parameter).
    own = {i: family(i) for i in roots}
    removable = {i for i, f in own.items() if f in REMOVABLE}
    hard = explained(removable)

    def feeders(i):
        """The nearest hard roots upstream of i: (fact, site) samples, through explained nodes only."""
        seen, todo, out = {i}, [i], []
        while todo and len(out) < 3:
            nxt = []
            for j in todo:
                for k in sorted(pred[j]):
                    if k in seen or k not in hard:
                        continue
                    seen.add(k)
                    if k in roots and k not in removable:
                        fa, si = min(roots[k], key=lambda r: (r[0] in SOFT_FACTS, r))
                        out.append(f"{fa}@{si}<-{names[k][2]}")
                    nxt.append(k)
            todo = nxt
        return out

    # The flows the analysis trusts (NullFix's trust_*.tsv): a removable root whose values come, through
    # declarations the analysis calls non-null, from an array slot rests on the analysis' word that the slot
    # is set: SLOT, with a sample.
    tpred = collections.defaultdict(set)
    slots = collections.defaultdict(list)
    if (out / "trust_edges.tsv").exists():
        for r in rows(out / "trust_edges.tsv"):
            tpred[(r[3], r[4], r[5])].add((r[0], r[1], r[2]))
        for r in rows(out / "trust_facts.tsv"):
            slots[(r[0], r[1], r[2])].append(r[4])

    def slot_samples(i, depth=6):
        start = names[i]
        seen, todo, found = {start}, [start], []
        for _ in range(depth):
            nxt = []
            for n in todo:
                for site in slots.get(n, [])[:1]:
                    found.append(f"element@{site}<-{n[2]}")
                for k in sorted(tpred.get(n, ())):
                    if k not in seen:
                        seen.add(k)
                        nxt.append(k)
            todo = nxt
            if found or not todo:
                break
        return found[:3]

    result = []
    fed_by = {}
    for i in roots:
        gone = len(full) - len(explained({i}))
        f = own[i]
        if i in removable and i in hard:
            f = "fed:" + f
            fed_by[i] = feeders(i)
        elif i in removable:
            sl = slot_samples(i)
            if sl:
                f = "slot:" + f
                fed_by[i] = sl
        result.append((gone, f, i))
    result.sort(key=lambda x: (-x[0], x[1], names[x[2]]))

    fam = collections.defaultdict(list)
    for gone, f, i in result:
        fam[f].append(i)

    with open(out / "roots.tsv", "w", encoding="utf-8") as w:
        w.write(
            "cascade\tfamily\tfile\tkind\tdeclaration\tin_edges\troots\twrites\tfed_by\n"
        )
        for gone, f, i in result:
            rs = collections.Counter(fa for fa, _ in roots[i])
            sites = sorted({s for _, s in roots[i]})[:3]
            ws = writes[i]
            wsum = (
                " ".join(
                    f"{k}x{v}"
                    for k, v in sorted(
                        collections.Counter(
                            w_[2] + ("/null" if w_[3] == "null" else "") for w_ in ws
                        ).items()
                    )
                )
                if ws
                else "0"
            )
            w.write(
                f"{gone}\t{f}\t"
                + "\t".join(names[i])
                + f"\t{len(pred[i])}\t"
                + ",".join(f"{k}x{v}" for k, v in sorted(rs.items()))
                + " "
                + " ".join(sites)
                + f"\t{wsum}\t"
                + " | ".join(fed_by.get(i, []))
                + "\n"
            )

    print(
        f"nullable declarations {len(names)}; explained {len(full)}; unexplained {len(unexplained)}; "
        f"rooted {len(roots)}; edges {sum(len(s) for s in succ.values())}; stray facts {stray_facts}"
    )
    print(f"{'family':24} {'roots':>6} {'sum cascade':>12} {'joint':>6}")
    for f in sorted(fam, key=lambda f: -len(fam[f])):
        ids = set(fam[f])
        joint = len(full) - len(explained(ids))
        s = sum(g for g, ff, _ in result if ff == f)
        print(f"{f:24} {len(ids):6} {s:12} {joint:6}")
    print(
        f"removable roots {len(removable)}, fed {sum(1 for i in removable if i in hard)}, "
        f"slot {sum(1 for _, f, _ in result if f.startswith('slot:'))}; "
        f"declarations every removable root explains alone (the ceiling of behaviour-keeping edits): {len(full) - len(hard)}"
    )
    for label, fs in (
        (
            "cheap (upstream edit)",
            ("check-only", "uninit:two-phase", "uninit:some-constructors"),
        ),
        ("map imprecision", ("check-shared-only",)),
        (
            "both",
            (
                "check-only",
                "uninit:two-phase",
                "uninit:some-constructors",
                "check-shared-only",
            ),
        ),
    ):
        ids = {i for f in fs for i in fam.get(f, [])}
        print(
            f"joint {label}: {len(ids)} roots, {len(full) - len(explained(ids))} declarations"
        )
    with open(out / "unexplained.tsv", "w", encoding="utf-8") as w:
        w.write("file\tkind\tdeclaration\tround\n")
        for i in unexplained:
            w.write("\t".join(names[i]) + f"\t{nodes[names[i]]}\n")


if __name__ == "__main__":
    main()
