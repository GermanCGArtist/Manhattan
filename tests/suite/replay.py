"""Regenerate failures using current fixtures and archived parameters (diagnostic only)."""
import argparse
import json
from pathlib import Path

import generate


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run", type=Path)
    parser.add_argument("out", type=Path)
    parser.add_argument("families", nargs="*")
    parser.add_argument("--distinct", action="store_true", help="one case per parameter combination")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=False)
    seen = set()
    for line in (args.run / "results.jsonl").read_text(encoding="utf-8").splitlines():
        result = json.loads(line)
        family = result["family"]
        if result["pass"] or (args.families and family not in args.families):
            continue
        key = (family, json.dumps(result["params"], sort_keys=True)) if args.distinct else result["id"]
        if key in seen:
            continue
        case = generate.make_case(generate.FAMILIES[family], result["params"], result["seed"])
        if not case or case["id"] != result["id"]:
            raise ValueError("Cannot reproduce " + result["id"])
        generate.write_case(case, args.out)
        seen.add(key)
    print(len(seen), "diagnostic cases")


if __name__ == "__main__":
    main()
