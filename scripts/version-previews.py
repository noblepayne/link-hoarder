#!/usr/bin/env python3
"""Snapshot the current preview files and rebuild a version index with deltas.

Every refresh overwrites the four preview files in place. This keeps a numbered
copy of each pull and an HTML index that says what changed between pulls, so a
title swap, tag edit or link removal is obvious without reading two files.

    preview695/
      index.html                  <- open this
      link-hoarder-rendered-ep695.html        (current)
      versions/v001/show.html, members.html, links.md, links-members.md, meta.json

Usage: python3 scripts/version-previews.py EP [dir]
"""

import datetime
import hashlib
import html
import json
import pathlib
import re
import shutil
import sys


def parse(m):
    """Pull title, description, tags, links and picks out of the preview files."""
    page = m["show"].read_text(encoding="utf-8")
    title = re.search(r"<title>(.*?)</title>", page, re.S)
    desc = re.search(r'<section class="description">(.*?)</section>', page, re.S)
    tags = re.search(r'<div class="tags">(.*?)</div>', page, re.S)
    text = m["links"].read_text(encoding="utf-8")
    links = [(t, u) for t, u in re.findall(r"^\* \[(.*?)\]\((.*?)\)", text, re.M)]
    return {
        "title": html.unescape(title.group(1).strip()) if title else "",
        "description": html.unescape(re.sub(r"<[^>]+>", " ", desc.group(1))).strip() if desc else "",
        "tags": [html.unescape(t) for t in re.findall(r"<span>(.*?)</span>", tags.group(1))] if tags else [],
        "links": links,
        "picks": [t for t, _ in links if t.startswith("Pick:")],
    }


def diff(prev, cur):
    """Short, human-readable changes from the previous snapshot."""
    if prev is None:
        return ["first snapshot"]
    out = []
    if prev["title"] != cur["title"]:
        out.append(f"title: {prev['title']} → {cur['title']}")
    if prev["description"] != cur["description"]:
        out.append("description changed")
    if prev["tags"] != cur["tags"]:
        added = [t for t in cur["tags"] if t not in prev["tags"]]
        removed = [t for t in prev["tags"] if t not in cur["tags"]]
        out.append(f"tags {len(prev['tags'])} → {len(cur['tags'])}"
                   + (f" (+{', '.join(added)})" if added else "")
                   + (f" (-{', '.join(removed)})" if removed else ""))
    # Compare (title, url) pairs: a title-only edit still changed the feed.
    p_pairs = {(t, u) for t, u in prev["links"]}
    c_pairs = {(t, u) for t, u in cur["links"]}
    added = [t for t, u in cur["links"] if (t, u) not in p_pairs]
    removed = [t for t, u in prev["links"] if (t, u) not in c_pairs]
    if added or removed:
        out.append(f"links {len(prev['links'])} → {len(cur['links'])}"
                   + (f"; + {', '.join(added[:8])}" if added else "")
                   + (f"; - {', '.join(removed[:8])}" if removed else "")
                   + (" …" if len(added) + len(removed) > 8 else ""))
    if prev["picks"] != cur["picks"]:
        out.append(f"picks: {', '.join(cur['picks']) or 'none'}")
    return out or ["no change"]


def main():
    if len(sys.argv) < 2:
        sys.exit("usage: version-previews.py EP [dir]")
    ep = sys.argv[1]
    directory = pathlib.Path(sys.argv[2] if len(sys.argv) > 2
                             else f"/tmp/opencode/preview{ep}")
    names = {
        "show": f"link-hoarder-rendered-ep{ep}.html",
        "members": f"link-hoarder-rendered-ep{ep}-members.html",
        "links": f"episode-links-ep{ep}.md",
        "links-members": f"episode-links-ep{ep}-members.md",
    }
    missing = [n for n in names.values() if not (directory / n).exists()]
    if missing:
        sys.exit("missing preview files: " + ", ".join(missing))

    versions = directory / "versions"
    versions.mkdir(parents=True, exist_ok=True)
    existing = sorted(p for p in versions.glob("v[0-9][0-9][0-9]") if p.is_dir())
    saved = {"show.html": "show", "members.html": "members",
             "links.md": "links", "links-members.md": "links-members"}
    fingerprint = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
    current_hashes = {f: fingerprint(directory / names[k]) for f, k in saved.items()}
    unchanged = bool(existing) and all(
        (existing[-1] / f).exists() and fingerprint(existing[-1] / f) == h
        for f, h in current_hashes.items())

    stamp = datetime.datetime.now().astimezone().isoformat(timespec="seconds")
    if unchanged:
        # An identical refresh is not a new pull — don't bury real changes in
        # duplicates. Just rebuild the index with the existing snapshots.
        n = int(existing[-1].name[1:])
    else:
        n = 1 if not existing else int(existing[-1].name[1:]) + 1
        target = versions / f"v{n:03d}"
        target.mkdir()
        for filename, kind in saved.items():
            shutil.copy2(directory / names[kind], target / filename)
        meta = parse({kind: target / filename for filename, kind in saved.items()})
        meta["saved"] = stamp
        meta["version"] = f"v{n:03d}"
        (target / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=2),
                                          encoding="utf-8")

    rows = []
    previous = None
    for version in sorted(versions.glob("v[0-9][0-9][0-9]")):
        metafile = version / "meta.json"
        current = json.loads(metafile.read_text(encoding="utf-8")) if metafile.exists() else None
        changes = diff(previous, current) if current else ["meta missing"]
        cell = "<br>".join(html.escape(c) for c in changes)
        links = version / "links.md"
        link_count = len(re.findall(r"^\* \[", links.read_text(encoding="utf-8"), re.M)) if links.exists() else "?"
        row = (
            f'<tr><td><a href="versions/{version.name}/show.html">{version.name}</a></td>'
            f'<td>{html.escape(current["saved"] if current else "?")}</td>'
            f'<td>{html.escape(current["title"] if current else "?")}</td>'
            f'<td>{link_count}</td><td>{cell}</td>'
            + "".join(f'<td><a href="versions/{version.name}/{f}">{label}</a></td>'
                      for f, label in [("show.html", "show"), ("members.html", "members"),
                                       ("links.md", "links"), ("links-members.md", "m-links"),
                                       ("meta.json", "meta")])
            + "</tr>"
        )
        rows.append(row)
        previous = current

    index = f"""<!doctype html>
<html lang="en"><head><meta charset="utf-8"><title>LUP {html.escape(str(ep))} preview versions</title>
<style>
body {{ font: 14px/1.5 system-ui, sans-serif; max-width: 80rem; margin: 2rem auto; padding: 0 1rem; }}
table {{ border-collapse: collapse; width: 100%; }}
th, td {{ border-bottom: 1px solid #ccc; padding: .45rem .55rem; text-align: left; vertical-align: top; }}
th {{ background: #eee; }}
</style></head>
<body>
<h1>LUP {html.escape(str(ep))} — preview versions</h1>
<p>Latest: <a href="{html.escape(names['show'])}">show</a> ·
<a href="{html.escape(names['members'])}">members</a> ·
<a href="{html.escape(names['links'])}">links</a> ·
<a href="{html.escape(names['links-members'])}">members links</a>.
Each numbered row is a frozen pull; "change" compares it with the one before.</p>
<table><thead><tr><th>Pull</th><th>Saved</th><th>Title</th><th>Links</th><th>Change from previous</th>
<th>Show</th><th>Members</th><th>Links</th><th>M-links</th><th>Meta</th></tr></thead>
<tbody>{''.join(reversed(rows))}</tbody></table>
</body></html>
"""
    (directory / "index.html").write_text(index, encoding="utf-8")
    print(f"file://{directory}/index.html")
    print("snapshot: " + ("unchanged, index rebuilt" if unchanged
                          else str(versions / f"v{n:03d}")))


if __name__ == "__main__":
    main()
