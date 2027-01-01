#!/usr/bin/env python3
"""Check relative links and heading anchors in all tracked Markdown files.

Only the standard library is used. External links are not checked.
Usage: python3 tools/check_links.py  (from any folder in the repository)
"""

import os
import posixpath
import re
import subprocess
import sys
from urllib.parse import unquote

FENCE = re.compile(r"^ {0,3}(`{3,}|~{3,})")
CODE_SPAN = re.compile(r"(`+)(?:(?!\n[ \t]*\n).)+?(?<!`)\1(?!`)", re.S)
COMMENT = re.compile(r"<!--.*?-->", re.S)
# The target of an inline link or image: ](target) or ](target "title")
INLINE = re.compile(r"\]\(\s*(<[^>\n]*>|(?:[^()\s]|\([^()\s]*\))*)(?:\s+\"[^\"]*\")?\s*\)")
# A reference definition: [name]: target
REFERENCE = re.compile(r"^ {0,3}\[[^\]^\n]+\]:[ \t]*(<[^>\n]*>|\S+)", re.M)
HEADING = re.compile(r"^ {0,3}#{1,6}[ \t]+(.*?)(?:[ \t]+#+)?[ \t]*$")
HTML_ANCHOR = re.compile(r"<a\s+(?:name|id)=[\"']([^\"']+)[\"']")
SCHEME = re.compile(r"^[a-zA-Z][a-zA-Z0-9+.-]*:")


def strip_fences(text):
    """Blank the lines of fenced code blocks and keep the line numbers."""
    lines = []
    fence = None
    for line in text.split("\n"):
        match = FENCE.match(line)
        if fence is None and match:
            fence = match.group(1)
            lines.append("")
        elif fence is not None:
            closing = match and match.group(1).startswith(fence)
            if closing and not line[match.end():].strip():
                fence = None
            lines.append("")
        else:
            lines.append(line)
    return "\n".join(lines)


def blank(match):
    return re.sub(r"[^\n]", " ", match.group(0))


def slug(heading):
    """The anchor GitHub gives a heading."""
    text = re.sub(r"!?\[([^\]]*)\]\([^)]*\)", r"\1", heading)
    text = re.sub(r"<[^>`]+>(?=(?:[^`]*`[^`]*`)*[^`]*$)", "", text)
    text = text.replace("`", "")
    # Emphasis marks go. Underscores inside a word stay.
    text = re.sub(r"(?<!\w)_+|_+(?!\w)", "", text)
    text = re.sub(r"[^\w\- ]", "", text.strip().lower())
    return text.replace(" ", "-")


def anchors(text):
    found = set()
    seen = {}
    body = strip_fences(text)
    for line in body.split("\n"):
        match = HEADING.match(line)
        if not match:
            continue
        base = slug(match.group(1))
        count = seen.get(base, 0)
        seen[base] = count + 1
        found.add(base if count == 0 else "{}-{}".format(base, count))
    found.update(HTML_ANCHOR.findall(body))
    return found


def links(text):
    """Yield (line number, target) for every link outside code and comments."""
    body = strip_fences(text)
    body = CODE_SPAN.sub(blank, body)
    body = COMMENT.sub(blank, body)
    for pattern in (INLINE, REFERENCE):
        for match in pattern.finditer(body):
            line = body.count("\n", 0, match.start(1)) + 1
            yield line, match.group(1).strip("<>")


def git(*args):
    return subprocess.check_output(("git",) + args).decode("utf-8")


def main():
    os.chdir(git("rev-parse", "--show-toplevel").strip())
    # Compare against the tracked names, so that a wrong letter case fails
    # on every file system.
    files = set(filter(None, git("ls-files", "-z").split("\0")))
    folders = {"."}
    for path in files:
        parent = posixpath.dirname(path)
        while parent:
            folders.add(parent)
            parent = posixpath.dirname(parent)

    texts = {}

    def read(path):
        if path not in texts:
            with open(path, encoding="utf-8") as handle:
                texts[path] = handle.read()
        return texts[path]

    errors = []
    checked = 0
    markdown = sorted(p for p in files if p.endswith(".md") and os.path.isfile(p))
    for source in markdown:
        for line, target in links(read(source)):
            if SCHEME.match(target) or target.startswith("//"):
                continue
            checked += 1
            path, _, anchor = target.partition("#")
            path = unquote(path)
            anchor = unquote(anchor)
            if not path:
                resolved = source
            elif path.startswith("/"):
                resolved = posixpath.normpath(path.lstrip("/") or ".")
            else:
                resolved = posixpath.normpath(posixpath.join(posixpath.dirname(source), path))

            if resolved not in folders and not (resolved in files and os.path.exists(resolved)):
                errors.append("{}:{}: missing file: {}".format(source, line, target))
            elif anchor:
                if resolved in folders:
                    resolved = posixpath.normpath(posixpath.join(resolved, "README.md"))
                if resolved.endswith(".md") and (
                    resolved not in files or anchor not in anchors(read(resolved))
                ):
                    errors.append("{}:{}: missing anchor: {}".format(source, line, target))

    for error in errors:
        print(error)
    print("{} files, {} relative links, {} broken".format(len(markdown), checked, len(errors)))
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
