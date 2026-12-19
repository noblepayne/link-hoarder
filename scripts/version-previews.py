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


def read_links(path, required=False):
    """(title, url) pairs from a link markdown file.

    Returns None when the file is absent and not required, so callers can tell
    "unknown" from "empty" — an empty list used to mean both, and a missing
    snapshot file silently read as "no members links".
    """
    if not path.exists():
        if required:
            raise SystemExit(f"missing required link file: {path}")
        return None
    text = path.read_text(encoding="utf-8")
    return [(t, u) for t, u in re.findall(r"^\* \[(.*?)\]\((.*?)\)", text, re.M)]


def parse(m):
    """Pull title, description, tags, links and picks out of the preview files."""
    page = m["show"].read_text(encoding="utf-8")
    title = re.search(r"<title>(.*?)</title>", page, re.S)
    desc = re.search(r'<section class="description">(.*?)</section>', page, re.S)
    tags = re.search(r'<div class="tags">(.*?)</div>', page, re.S)
    links = read_links(m["links"], required=True)
    # The members edition is a separate list; diffing only the public set hid
    # real changes (698 v002->v003 lost 21 members links while public was
    # unchanged and the column said "no change").
    members = read_links(m["links-members"], required=True)
    return {
        "title": html.unescape(title.group(1).strip()) if title else "",
        "description": html.unescape(re.sub(r"<[^>]+>", " ", desc.group(1))).strip() if desc else "",
        "tags": [html.unescape(t) for t in re.findall(r"<span>(.*?)</span>", tags.group(1))] if tags else [],
        "links": links,
        "members": members,
        "picks": [t for t, _ in links if t.startswith("Pick:")],
    }


def split_changes(prev_list, cur_list):
    """(added, removed, retitled) between two (title, url) lists.

    A title-only edit is a rename, not an add+remove: reporting it as both
    buried real changes in noise whenever an editor prefixed a batch of titles.
    """
    prev_list = prev_list or []
    cur_list = cur_list or []
    prev_by_url = {u: t for t, u in prev_list}
    cur_by_url = {u: t for t, u in cur_list}
    added = [t for t, u in cur_list if u not in prev_by_url]
    removed = [t for t, u in prev_list if u not in cur_by_url]
    retitled = [(prev_by_url[u], cur_by_url[u]) for u in cur_by_url
                if u in prev_by_url and prev_by_url[u] != cur_by_url[u]]
    return added, removed, retitled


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
    added, removed, retitled = split_changes(prev["links"], cur["links"])
    if added or removed or retitled:
        out.append(f"links {len(prev['links'])} → {len(cur['links'])}"
                   + (f"; + {', '.join(added[:8])}" if added else "")
                   + (f"; - {', '.join(removed[:8])}" if removed else "")
                   + (f"; retitled {len(retitled)}" if retitled else "")
                   + (" …" if len(added) + len(removed) > 8 else ""))
    # Members set separately: it can change while the public set does not,
    # which is exactly what happens when material moves across the scope line.
    m_prev, m_cur = prev.get("members"), cur.get("members")
    if m_prev is None or m_cur is None:
        out.append("members unknown (no snapshot file)")
    else:
        m_added, m_removed, m_retitled = split_changes(m_prev, m_cur)
    if m_prev is not None and m_cur is not None and (m_added or m_removed or m_retitled):
        out.append(f"members {len(prev.get('members', []))} → {len(cur.get('members', []))}"
                   + (f"; + {', '.join(m_added[:8])}" if m_added else "")
                   + (f"; - {', '.join(m_removed[:8])}" if m_removed else "")
                   + (f"; retitled {len(m_retitled)}" if m_retitled else "")
                   + (" …" if len(m_added) + len(m_removed) > 8 else ""))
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
        if current is not None and "members" not in current:
            # snapshots taken before the members delta existed: recover the
            # list from the frozen markdown so older pulls still diff properly
            # leave None when the file is absent: unknown must not read as empty
            current["members"] = read_links(version / "links-members.md")
        changes = diff(previous, current) if current else ["meta missing"]
        cell = "<br>".join(html.escape(c) for c in changes)
        links = version / "links.md"
        link_count = len(re.findall(r"^\* \[", links.read_text(encoding="utf-8"), re.M)) if links.exists() else "?"
        mlinks = version / "links-members.md"
        member_count = len(re.findall(r"^\* \[", mlinks.read_text(encoding="utf-8"), re.M)) if mlinks.exists() else "?"
        row = (
            f'<tr><td><a href="versions/{version.name}/show.html">{version.name}</a></td>'
            f'<td>{html.escape(current["saved"] if current else "?")}</td>'
            f'<td>{html.escape(current["title"] if current else "?")}</td>'
            f'<td>{link_count}</td><td>{member_count}</td><td>{cell}</td>'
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
<table><thead><tr><th>Pull</th><th>Saved</th><th>Title</th><th>Links</th><th>Members</th><th>Change from previous</th>
<th>show.html</th><th>members.html</th><th>links.md</th><th>m-links.md</th><th>meta</th></tr></thead>
<tbody>{''.join(reversed(rows))}</tbody></table>
</body></html>
"""
    (directory / "index.html").write_text(index, encoding="utf-8")
    print(f"file://{directory}/index.html")
    print("snapshot: " + ("unchanged, index rebuilt" if unchanged
                          else str(versions / f"v{n:03d}")))


if __name__ == "__main__":
    main()
