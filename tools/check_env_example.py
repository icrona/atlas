#!/usr/bin/env python3
"""Compare .env.example with the environment variables the code reads, and refuse a host port used twice.
Standard library only.

A listed variable is a line "NAME=" or "# NAME=". A read variable is found by the patterns below.
Usage: python3 tools/check_env_example.py  (from any folder in the repository)
"""

import os
import re
import subprocess
import sys

NAME = r"([A-Z][A-Z0-9_]+)"
# (which files, what reading a variable looks like there)
READS = [
    (r"^infra/compose/compose\.yaml$", [r"(?<!\$)\$\{" + NAME]),
    # In shell scripts, upper case with a default or a check means that it comes from the environment.
    (r"\.sh$", [r"\$\{" + NAME + r":?[-?]"]),
    (r"\.go$", [r"Var\s*=\s*\"" + NAME + "\"", r"os\.(?:Getenv|LookupEnv)\(\"" + NAME + "\""]),
    (r"\.java$", [r"require\(\w+, \"" + NAME + "\"", r"(?:getenv|getProperty)\(\"" + NAME + "\""]),
    (r"application\.yaml$", [r"\$\{" + NAME]),
    (r"\.ts$", [r"(?:process|import\.meta)\.env\." + NAME]),
]
# Not for a person to set: set by a build step or by CI, or by the PostgreSQL image for its init script.
SET_BY_OTHERS = {"BUF_BIN", "CI", "POSTGRES_USER", "POSTGRES_DB"}


def shared_ports(path):
    """Two containers cannot bind one host port, and git merges two such lines without a conflict."""
    with open(path, encoding="utf-8") as handle:
        ports = re.findall(r"^(?:# )?(ATLAS_[A-Z0-9_]*PORT)=(\d+)", handle.read(), re.M)
    names = {}
    for name, port in ports:
        names.setdefault(port, []).append(name)
    return [f"{path}: {' and '.join(same)} are both port {port}" for port, same in names.items() if len(same) > 1]


def main():
    os.chdir(subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip())
    files = subprocess.check_output(["git", "ls-files", "--cached", "--others", "--exclude-standard"], text=True)

    read = {}
    for path in files.splitlines():
        # Tests set their own variables.
        if "_test." in path or ".test." in path or not os.path.isfile(path):
            continue
        for where, patterns in READS:
            if re.search(where, path):
                with open(path, encoding="utf-8") as handle:
                    text = handle.read()
                for pattern in patterns:
                    for name in re.findall(pattern, text):
                        read.setdefault(name, path)

    # The version pins are read from versions.env, not from a person's environment.
    with open("versions.env", encoding="utf-8") as handle:
        pins = set(re.findall(r"^" + NAME + "=", handle.read(), re.M))
    with open(".env.example", encoding="utf-8") as handle:
        listed = set(re.findall(r"^(?:# )?" + NAME + "=", handle.read(), re.M))

    wanted = set(read) - pins - SET_BY_OTHERS
    problems = [f"{name} is read by {read[name]} and is not in .env.example" for name in sorted(wanted - listed)]
    problems += [f"{name} is in .env.example and nothing reads it" for name in sorted(listed - wanted)]
    for path in ("infra/compose/dev.env", ".env.example"):
        problems += shared_ports(path)
    for problem in problems:
        print(problem, file=sys.stderr)
    if not problems:
        print(f".env.example lists the {len(listed)} variables that are read.")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
