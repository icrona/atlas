#!/usr/bin/env python3
"""Prints the score and the surviving mutants of a PIT XML report. "make mutation" runs it.

In GitHub Actions it also writes them to the job summary. The threshold is enforced by PIT, not here.
"""

import os
import sys
import xml.etree.ElementTree as ET


def main(report):
    try:
        mutants = ET.parse(report).getroot().findall("mutation")
    except (OSError, ET.ParseError) as error:
        return fail(f"Mutation score: unknown, no readable PIT report ({error.__class__.__name__}).")
    if not mutants:
        return fail("Mutation score: unknown, the PIT report has no mutants.")

    survivors = [m for m in mutants if m.get("detected") != "true"]
    detected = len(mutants) - len(survivors)
    # Cut, not rounded, so that a score below a threshold never reads as equal to it.
    score = detected * 1000 // len(mutants) / 10
    line = f"Mutation score: {score:.1f} % ({detected} of {len(mutants)} mutants detected, {len(survivors)} not)."
    rows = [
        f"{m.findtext('sourceFile')}:{m.findtext('lineNumber')} {m.findtext('mutatedMethod')}: "
        f"{m.findtext('description')} ({m.get('status')})"
        for m in survivors
    ]

    print(line)
    for row in rows:
        print(f"  {row}")
    write_summary([line, ""] + [f"- `{row}`" for row in rows])
    return 0


def fail(message):
    print(message, file=sys.stderr)
    write_summary([message])
    return 1


def write_summary(lines):
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if path:
        with open(path, "a", encoding="utf-8") as summary:
            summary.write("\n".join(lines) + "\n")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("usage: mutation_summary.py <mutations.xml>")
    sys.exit(main(sys.argv[1]))
