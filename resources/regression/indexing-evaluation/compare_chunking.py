"""Summarize source-aware evidence traces from ChunkingComparisonTest."""
import csv
from collections import defaultdict
from pathlib import Path
from statistics import mean

ROOT = Path(__file__).resolve().parents[3]


def summarize(path):
    groups = defaultdict(dict)
    with path.open(encoding="utf-8") as stream:
        for row in csv.DictReader(stream):
            groups[row["split"], row["budget"], row["arm"]][row["id"]] = row

    print("split,budget,arm,n,docHit10,evidenceHit1,evidenceMRR10,full,strictFull,meanChars,searchable,parents,indexChars")
    for (split, budget, arm), by_id in groups.items():
        if arm.endswith("_RAW"):
            expanded = groups[split, budget, arm[:-4]]
            assert by_id.keys() == expanded.keys()
            assert all(row["ranking"] == expanded[key]["ranking"] for key, row in by_id.items())
        rows = list(by_id.values())
        ranks = [int(row["firstEvidenceRank"]) for row in rows]
        print(split, budget, arm, len(rows), sum(int(r["docRank"]) > 0 for r in rows),
              ranks.count(1), round(mean(1 / rank if rank else 0 for rank in ranks), 3),
              sum(r["covered"] == r["required"] for r in rows),
              sum(r["strictCovered"] == r["required"] for r in rows),
              round(mean(int(r["chars"]) for r in rows)), rows[0]["searchable"],
              rows[0]["parents"], rows[0]["indexChars"], sep=",")


if __name__ == "__main__":
    summarize(ROOT / "rag/target/chunking-comparison.csv")
