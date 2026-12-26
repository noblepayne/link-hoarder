# Session state — Fireside automation (written 2026-10-11, branch `ep687-audio-flow`)

Read this first after a compaction or fresh session. Everything below is
ground truth as of the last pushed commit. `/tmp/opencode/*.clj` scratch
scripts are GONE (tmpfs) — the repo (code + runbook + REPL comments) is the
complete record. Start there, not in /tmp.

## Where things live

- Repo: `~/src/link-hoarder` (this dir), branch `main`
  (`ep687-audio-flow` is fully merged).
- Docs: `EPISODE-RUNBOOK.md` (weekly procedure), `GUIDE.md` (sponsor onboarding),
  `(comment ...)` scratch blocks in both `src` files (parameterized REPL template).
- Creds: `.env` in repo root (`FIRESIDE_BASE_URL=https://app.fireside.fm`,
  `FIRESIDE_USER`, `FIRESIDE_SECRET`). Load with `set -a; . ./.env; set +a`.
- Checks: `clojure -X:test`, `nix run nixpkgs#cljfmt -- check src/ test/`,
  `nix run nixpkgs#clj-kondo -- --lint src test` (currently zero/zero).

## Fresh episode checklist (693+)

Inputs needed before starting: doc URL, Fireside drafts on both feeds (guids),
and the workdir bundle: `(Ads)` + `(Premium)` FLACs, `(Ads)` Ads.csv, and both
chapters CSVs. Missing any one of these blocks a feed, not the whole run.

1. **Scrape.** `(prepare-data DOC podcast {:scope :show})` is the published set;
   `{:scope :all}` is the members edition (never published). LUP and ad-free
   share the show set.
2. **Doc gates.** `(lh/pick-audit zip)` must be `:ok? true` (every pick heading
   starts with `Pick:`/`Bonus Pick:`). Title must be one line — multi-line
   titles concatenate. Check tag count; a 4-tag tail means the audit hasn't run.
3. **Fireside sync.** set-show-meta both feeds; purge+add links both (show
   scope); sync each feed's own chapters CSV; set-participants! with the three
   hosts plus the guest's numeric checkbox id (look it up on the edit page —
   the person UUID is not the checkbox value).
4. **Sponsors (main only).** Timecodes come from the Ads CSV. `plan-sponsors`
   first, read `:op`/`:new-sponsor?`, then `apply-plan!` with `:commit?` equal
   to the episode guid. Sale/episode-specific copy gets its own campaign
   (`create-campaign!`) so past episodes keep theirs.
5. **Encode.** `ffmpeg -i in.flac -c:a pcm_s16le out.wav` then
   `lame -m j --lowpass 20.5 -q 0 -b 128 --tn <EP>`. Do NOT rely on `flac -d`:
   it failed on 692 with a metadata END_OF_STREAM error while `flac -t` passed.
   Delete WAVs immediately; encode sequentially when disk is tight.
6. **Audio.** `upload-and-verify-mp3` in a loop up to 4 passes per feed; the
   first passes come back chapterless. Success is `:report {:verified true}`.
7. **/tmp/data.** Write the 17-key payload (guid, title, description, tags,
   sponsors with Fireside identity, guests, links, links-members,
   sponsorships, episode, show, doc, lup-guid, adfree-guid, chapters, audio,
   published) and update it as each phase lands. feed-fusion consumes it.
8. **Publish.** Ad-free and LUP can go separately; time snaps DOWN to the
   quarter hour Pacific. Confirm both public pages after.

### /tmp/data payload contract (feed-fusion staging)

**`:chapters` must carry rows, not counts.** Fixed 2026-12-13: the payload used
to store `{:lup 10 :adfree 10}` from `fetch-chapter-ids`, so `:chapters :ok`
meant only "both feeds have the same non-zero count" — an empty or mis-titled
list passed. `/tmp/data` now ingests the editor CSVs directly:

```clojure
{:lup   [{:name "Intro" :timecode "00:00:00" :start-seconds 0.0} …]
 :adfree [{…}]}
```

Plain arrays, one per feed. An earlier `{:count n :rows [...]}` shape satisfied
the schema's `:map` but read as an EMPTY array to any consumer that iterated the
value, and `:chapters :ok` could not tell the difference — flagged two weeks
running (697, 698). Counts are `(count …)`, never stored.

The check now requires: rows present on both feeds, equal counts, **and both
lists starting at 0.00**. If a CSV's first chapter is not at 0, prepend an
`Intro` before treating it as ready — 697's CSV already starts at
`Intro 0.00`, so no prepend was needed. (feed-fusion derives its own
`:chapters` from `:chapters-source`, the CSV path, so this payload key is
informational — but it must not lie.)

**Ad slots (`:ad-slots`).** Added 2026-12-13. The Ads CSV used to be consumed
only for the timecode of each *named* sponsor, so `Dynamic N` markers — where
ART19 injects — vanished from every record. `/tmp/data` now carries the CSV
rows verbatim:

```clojure
[{:number 1 :name "Nebula" :start-seconds 79.33 :end-seconds 141.01
  :start-timecode "00:01:19" :end-timecode "00:02:21"} …]
```

This is deliberately WIDER than feed-fusion's canonical contract:
`SponsorTiming` in `feed-fusion/src/noblepayne/schemas.clj` is `{:name :start}`
and is what lands in `data/episodes/<show>/<ep>.edn` as `:sponsor-timings`
(via `parse-sponsor-timings`, which does include Dynamic rows but drops end
times and slot number). Do not invent a third shape — `:ad-slots` is the
staging record, `SponsorTiming` is the stored one. If ends are ever needed
downstream, widen `SponsorTiming` first, then map to it.

`:status` is one of `:preliminary`, `:ready`, `:published`. `:final?` is true
only at `:published`, so a consumer can tell "this is the payload that went
live" from "this is a snapshot of work in progress".

`:checks` carries one verdict per section — `:ok`, `:partial`, or `:pending` —
and `:pending` lists every section that is not `:ok` (`:partial` counts as
pending). `:updated-at` is ISO-8601 with the Pacific offset.

| Section | `:ok` means |
|---|---|
| `:meta` | title and description non-blank |
| `:links` | both feeds carry the same count as the doc's show set |
| `:tags` | more than the four house tags (4 = `:partial`, episode tags missing) |
| `:participants` | hosts written to the main feed |
| `:chapters` | both feeds carry non-empty chapter **arrays** of equal length, each starting at 0.00 |
| `:audio` | `mp3-status` reports a URL and no error on both feeds |
| `:sponsors` | main feed has at least as many sponsorships as the doc lists |

Treat a section as trustworthy only when its check is `:ok`; anything else
means the value is a draft. Sponsor `:timecode` stays nil until the Ads CSV
lands, and `:campaign` may change at `apply-plan!` time (e.g. Hostinger's
sale campaign) — those are decided against live copy, not guessed here.

### Building and checking the payload (repo command since 2026-12-26)

`src/noblepayne/stage.clj` is the producer. The per-episode scratch scripts that
used to be cloned from the previous week are gone — that cloning is how 698's
Ads CSV reached 699 and nearly retimed a sponsor read.

```bash
clojure -M -m noblepayne.stage --episode N --doc URL \
  --lup-guid G --adfree-guid G \
  --ads-csv P --chapters-lup P --chapters-adfree P \
  [--chapters-lup-source P] [--override-note TEXT] [--pin Sponsor=Campaign]
```

- Writes `feed-fusion/staging/<show>/<EP>.edn` and a copy at `/tmp/data`.
- **Refuses input paths that do not contain `--episode`** (unless
  `--allow-mismatch`); unknown flags throw instead of being ignored.
- `:provenance` carries generator repo + sha, doc sha256, per-input sha256, live
  feed status, and `:overrides`.
- `--check FILE` compares a record to the live feed (chapters, links, published)
  and exits non-zero on drift.
- Hand corrections are **derived**, not declared: give the editor's original CSV
  as `--chapters-lup-source` and the deviation lands in `:overrides` with the
  source row quoted. Never edit a pushed value without that trail.
- Anything the payload can read from the feed (published flags, chapter state)
  is read, not assumed — a hardcoded `false` there once made `/tmp/data` claim an
  episode was unpublished after it had been scheduled.

`feed-fusion/staging/README.md` is the consumer-side schema doc.

## Episode state (all live, all verified on public pages)
- **697 "Holiday Homelab 2: Homelab Harder" — LIVE 2026-12-13 17:15 PST, both
  feeds together.** LUP `79c9365b-42f4-4670-9102-837935231cb6` / adfree
  `e4b476c8-3a7a-4229-880e-11d1f730e1d2`. Doc
  https://h.docs.lol/_hpfYyc3S2GWeSQ70z-6kQ. 35 links both feeds (39 members),
  38 tags, 10/10 chapters each feed's own CSV, audio verified first pass.
  Sponsors: Nebula 1m19s, Quince 0s, Namecheap 0s (CSV had only Nebula plus two
  `Dynamic N` slots). First episode where `/tmp/data` carried `:ad-slots` and
  real chapter rows. Preview v007 approved before the bundle arrived.

- **697 "Holiday Homelab 2: Homelab Harder" — DOC/PREVIEW APPROVED, not
  published.** Wes approved preview v007 on 2026-12-13; the doc has been
  byte-stable across v004–v007. LUP `79c9365b-42f4-4670-9102-837935231cb6` /
  adfree `e4b476c8-3a7a-4229-880e-11d1f730e1d2`. Doc
  https://h.docs.lol/_hpfYyc3S2GWeSQ70z-6kQ. 35 show / 39 members links,
  38 tags, 3 sponsors (Nebula, Quince, Namecheap — no Aura). Sponsors attached
  at 0s, awaiting the Ads CSV for retime. Pending: chapters, audio,
  sponsor-times. Preview hosted at
  `feeds.jupiterbroadcasting.com/previews/lup/79c9365b-…/` (v001–v007).
  Remaining work is bundle-side only: CSVs, FLACs, encode, upload, verify.
- **696 "Pickled Picks for Picky People" — LIVE 2026-12-06 17:00 PST, both
  feeds together.** LUP `6ef08223-50d0-4e3a-9c1b-e8aa6d9c6028` / adfree
  `cb5bc712-01b9-4bf8-98b8-96523819ef8c`. Doc
  https://h.docs.lol/Ly6kMJwjQKCH2KvWhgYk7Q. 35 links both feeds (69 members),
  79 tags, 5/5 chapters each feed's own CSV, audio verified first pass.
  Sponsors: Nebula 52s, Aura Frames 30m51s (CSV says "Aura" — retimed by guid),
  Quince 0s, Namecheap 0s. Quince was onboarded this episode. Namecheap copy
  was rewritten deliberately so past pages stop advertising a finished sale —
  see runbook §5d. Scraper gained trailing-slash dedupe (per scope only; the
  two editions are not deduped against each other).

- **695 "Crouching Echo, Hidden Mouse" — LIVE 2026-11-29 17:00 PST, both
  feeds together.** LUP `fa444ec0-99c3-4478-a597-b3bfd3c60f3b` / adfree
  `5e641ffe-338c-48be-a22f-78ac174bdc17`. Doc
  https://h.docs.lol/MWH203n6RcOsCylmAmZ9uQ. 44 links both feeds (47 members),
  56 tags, 5/5 chapters each feed's own CSV, audio verified on the first pass.
  Sponsors: Nebula 1m14s, Aura Frames 33m16s (CSV name matched this week),
  Namecheap 0s (dynamic). Doc/preview v008 was approved before the audio
  landed; publish date taken from the Pacific clock (file mtimes said Nov 30
  UTC) — see gotcha 12. Previews hosted publicly on R2 under a GUID prefix.

- **694 "First Class Citizen" — LIVE 2026-11-22 16:30 PST, both feeds
  together.** LUP `3a6bfa32-e8f6-4294-8063-48db521d2092` / adfree
  `74d2e017-2460-496b-9dc2-0dc3270413b8`. Doc
  https://h.docs.lol/gDJ6OEkQTQ2RQS0Ag0OwQQ. 40 links both feeds (49 members),
  72 tags, 6/6 chapters each feed's own CSV, audio verified on the first pass
  for both. Sponsors attached at 0s for team review, then retimed: Nebula 50s,
  Aura Frames 24m53s, Hostinger BFCM 2026 39m57s, Namecheap 0s (no CSV row).
  Aura Frames is canonical; the Ads CSV shorthand "Aura" is editor-side only.
  Doc moved repeatedly during prep — one scrape now feeds Fireside, previews
  and /tmp/data together so artifacts cannot disagree.

- **693 "Two Cities, One Linux" — LIVE 2026-11-15 21:15 PST, both feeds
  together.** LUP `8bb69d65-59ba-4ac8-b186-1ce10e9819a2` / adfree
  `0b17b3f2-83dc-4127-b709-1898c2959d80`. Doc
  https://h.docs.lol/tLR5yvPgSvCfAmfN1SaoLg. 41 links both feeds (45 members),
  90 tags, 7/7 chapters each feed's own CSV, audio verified 7/7 on the first
  pass for both. Sponsors: Nebula 52s, Incogni 0s, Namecheap 0s, Hostinger
  28m03s on Hostinger Black Friday. The Ads FLAC is named
  `Linux Unplugged <EP>.flac` (no "(Ads)" suffix) — ffprobe the pair before
  encoding rather than trusting the filename.


- **687** LUP `c77dd843-0a44-4dec-9439-6e7a78f340a6` / adfree `12359b43-105b-4997-926c-b5eb2d9f8b27`:
  Public since 2026-10-04. 15 links, 7 chapters, LUP sponsors (membership,
  Nebula, Connecten), chapter-verified audio both feeds.
- **688 "Eyes on Deck"** LUP `0faf7699-79d1-4814-bab2-1b805b0c9b7c` / adfree
  `2206fdae-b7f1-4bba-ad17-c2bd0ef04576`: Public since 2026-10-11 16:45 PT.
  29 links, 7 chapters, 3 hosts fixed mid-week (see below), sponsors Nebula +
  Hostinger (AI Builder, UNPLUGGED) + membership, chapter-verified audio both.
- 687 workdir files were cleaned; 688 FLACs/MP3s/CSVs live in
  `~/Downloads/workdir/` (disk routinely 95% — delete WAVs immediately).

## Standing conventions (Wes's rules — do not reinterpret)

- Workdir cleanup/archive is documented as `EPISODE-RUNBOOK.md` §9. Masters go
  to rsync.net via `feed-fusion/scripts/archive-episode.sh` (receipt in
  `feed-fusion/archive/`); `download.zip` and the MP3s are disposable only
  after that verifies. Until §9 runs, the episode's masters are on one disk.

- LUP: publish immediately — Public + publish time snapped DOWN to quarter-hour PT.
- Hosts default: Chris 1848, Wes 1849, Brent 2108. NO guests unless named.
  (`set-participants!`; adfree podcast has no roster at all.)
- Three editions: LUP and ad-free **share the same links** (`:scope :show`);
  the members edition gets the extra above-the-line links (`:scope :all`) and
  is NOT published. Sponsors on LUP only.
- Sponsor copy lives in the doc's `#### SPONSORS` block; `sync-episode-sponsors!`
  reconciles it (create + message + attach). A leading "Name:" is stripped by
  the parser, because the site renders the title as a heading. Script stays blank.
- Every doc update = full resync (meta + links) + fresh previews.
- Publish approval always required. Never auto-publish.
- **Scope stop markers** (added 2026-12-14): `### End Show Links` stops the
  public scan only; `### End Links` stops both. Lets a doc mark post-show links
  as members-only without a separate members section. Runbook §1.
- **feed-fusion is the source of truth** (Wes, 2026-11-30): episode identity,
  provenance, archive receipts and feed/R2 sidecars live there. This repo is
  the Fireside adapter plus the doc scraper; when they disagree, feed-fusion
  wins, and new cross-cutting features go to feed-fusion, not here.
- Sponsor prep is two steps when the Ads CSV is late: attach all sponsors at
  `0s` with the right campaigns, let the team verify the list, then retime from
  the CSV with `sync-sponsorship-times`. `/tmp/data` tracks these separately as
  `:sponsors` and `:sponsor-times`. Never rewrite a shared campaign for one
  episode's copy — pin a sale campaign via `:campaign-titles`.
- **Guest metadata conflicts: ask, don't guess** (Wes, 2026-11-28). When a doc
  guest bio/href disagrees with the site people file, surface both and ask.
  The long-term goal is for the doc to drive site updates; that plumbing does
  not exist yet, so no silent precedence rule for now.
- **Sponsor copy propagation is decided by placement** (Wes, 2026-11-30):
  embedded reads (baked into the master) may share a campaign and should be
  updated as the deal changes — past pages are meant to follow. Dynamic
  (ART19-inserted) campaigns must not be rewritten for a new deal; variant
  them. Full rule in `EPISODE-RUNBOOK.md` §5d.
- **When unsure, ask Wes.** This sponsor/campaign ontology is new and still
  being worked out; do not infer policy from a single data point (paid for
  2026-11-30: a correct copy change was briefly "fixed" back to the old sale
  text because it looked like collateral damage).
- Members-only links are a separate pass; an episode with equal show/members
  counts is simply not done yet, not a bug. For 695 the team will add them
  later.
- 695 sponsor set is assumed final for now (Nebula, Aura Frames, Namecheap
  Black Friday; Hostinger parked). Wes re-checks sponsors and the stale-looking
  Namecheap BF copy on 2026-11-29 — revisit if he changes either.
- **695 doc/preview approved shippable 2026-11-29 (Wes).** v008 is the
  accepted preview version on R2; no further doc edits expected. The edited
  audio does not exist yet — remaining work is the Ads/Premium CSVs and FLACs,
  chapters, sponsor retime, audio upload/verify, then publish on approval.

## Proven gotchas (all in code comments + tests — this is the index)

1. POST 302s, then VERIFY by re-read: never trust status; never auto-follow
   redirects (follow-up GET re-sends POST headers → 500). curl, no follow.
2. S3 temp URLs must use RAW slashes: `%2F`-encoded makes CarrierWave report
   "Temp file no longer exists" on a fetchable file (`temp-file-url`).
3. Chapters embed on the SECOND processing, not the first — always use
   `upload-twice-and-verify-mp3` (no delete step; re-attach over the top).
4. Rails renders `ignore_cover`/`ignore_chapters` OUTSIDE `<form>` with
   `form=` — scrape page-wide, not subtree. Five identical `_method` inputs
   exist page-wide: never value-equality match (was `_method` x5).
5. Sponsorship forms take urlencoded, never multipart (500s).
6. `check_mp3_status` failure shape `{:error true :error-message}` must
   propagate — never read `:url` alone.
7. Episode lock: `/tmp/opencode/episode-<guid>.lock` (gone after reboot).
8. Drafts can carry wrong hosts — check participants before publishing.
9a. Sponsor writes go through plan-sponsors -> apply-plan! (or the
   sync-episode-sponsors! wrapper). `read-sponsorships` refuses to report zero
   unless it positively saw the page (new-sponsorship link + rendered==parsed),
   because zero rows would otherwise authorize re-attaching everything. A
   commit-then-throw counts as success on re-read, so retries cannot duplicate.
   `delete-sponsorship!` rolls back one row by guid.
9. Fireside `/update_campaigns` broke 2026-10-25 (422 for every sponsor and
   episode, incl. published). Do not use it. Chain now: campaigns come from
   the sponsor's `/campaigns` index (uuids), and the sponsorship POST needs the
   **numeric** Rails id, which is only exposed as `id="edit_campaign_<n>"` on
   the campaign edit page. `add-sponsorship` resolves uuid -> numeric itself.
   Known ids: Nebula "Managed Nebula" 2069, Hostinger "Hostinger AI Builder"
   2142, Incogni 2143, Namecheap 2144.
10. Workdir filenames reflect a human editor, not a schema. 693 arrived as
   `Linux Unplugged 693.flac` (the Ads cut) next to `Linux Unplugged 693
   (Premium).flac`, with no `(Ads)` suffix — the editor had a long day. Never
   infer the feed from the filename: `ffprobe` both FLACs, pick the longer one
   as Ads, confirm against the two chapter CSVs, then rename to the convention
   before encoding. Cheap check, expensive mistake.
11. Operator scaffolding hides in plain links. 694's doc carried
   `Boosts!` -> `http://100.120.212.39:3223/...`, a tailnet address that
   parses as an ordinary link and would have shipped to both feeds.
   `unpublishable-link?` now drops private/loopback/CGNAT/.local addresses
   alongside h.docs.lol; if a new internal endpoint appears, extend that
   predicate, not the doc.
12. **Publish date comes from `TZ=America/Los_Angeles date` at publish time**,
   snapped down to the quarter hour. Editor file mtimes are UTC and can read
   as the next day (695 files said Nov 30 while Pacific time was still Nov 29
   17:01), and session "today" headers have been wrong too — neither is a
   source for the publish timestamp. Wes flagged that earlier dates were off.

13. **`(str hickory-node)` is EDN, not HTML.** A parsed Fireside page prints as
   `{:tag :a, :attrs {:data-method "delete", :href "..."}}`. A regex written
   against HTML attributes (`data-method="delete" href="..."`) matches nothing
   and fails silently — paid for 2026-12-07 in `delete-campaign!`, where the
   first "fix" was a raw-HTML refetch based on a wrong diagnosis (attribute
   reordering) that the probe disproved. Read parsed pages as data
   (`hs/select` + `:attrs`); the helpers `delete-anchor-href` /
   `meta-csrf-token` exist for exactly this, with tests that fail on the
   string-matching version.

14. `sync-sponsorship-times` matches the Ads CSV name to the Fireside sponsor
   title EXACTLY. 694's CSV says "Aura", the doc and sponsor say "Aura Frames",
   so the helper finds no row — retime that one by sponsorship guid with
   `set-sponsorship-timecode`. "Aura Frames" is the canonical name (Wes,
   2026-11-22); never rename the sponsor to match editor shorthand. Check CSV
   names against sponsor titles before a retime pass. Namecheap had no CSV row
   at all and stays at 0s by design.

## Open / deferred (not blockers)

- Feed fan-out (parallel LUP+adfree; locks already per-guid).
- Old `RUNBOOK.md` has stale 687-era notes; `EPISODE-RUNBOOK.md` is canonical.
- Nice-to-haves: curl `-K` cookie file, login verification fn, session fast
  path, optgroup/single-quote edge cases in scrapers.

## 689 tag decision (approved 2026-10-18)

Feed order, specific-first, house tail intact:
`Aaron Seigo, KDE, Plasma 6.8, KDE documentary, KDE 4.0, Wayland, Elixir, Esri, Konveyor, RememberWindowPositions, open source, Linux Unplugged, Linux Podcast, Jupiter Broadcasting`.
Doc paste (least-specific-first, pipeline net-reverses):
`Jupiter Broadcasting, Linux Podcast, Linux Unplugged, open source, RememberWindowPositions, Konveyor, Esri, Elixir, Wayland, KDE 4.0, KDE documentary, Plasma 6.8, KDE, Aaron Seigo`.
Deferred idea: separate `?members` tag set for the adfree/members feed — not needed for 689, revisit later.

**689 "First Kontact" — LIVE 2026-10-18 15:30 PT both feeds.** Meta, links 22×2,
chapters 7/6, sponsors (Nebula + membership), 3 hosts + Seigo (34606), audio
verified 7/7 + 6/6 (3 passes each — twice is a minimum, not a guarantee).
Public-confirmed both pages. /tmp/data EDN + /tmp/data-desc-689.txt current.

**692 "Ubuntu's Core Reset" — LIVE 2026-11-08. Ad-free 08:00 PST, main 08:45 PST.**
LUP `369cb64a-440a-4255-ae7f-ad8433eed283` / adfree
`288ac143-955f-4995-91b5-8fcf1ffb4716`. Doc https://h.docs.lol/ad5Q-NjaRQCaG1Jfm3go9Q.
43 links both feeds, 70 tags, 7/7 chapters, audio verified 7/7 (LUP 3 passes,
adfree 2). Guest Jon Seager (31952). Sponsors: Nebula 45s, Incogni 0s,
Namecheap 0s, Hostinger 22m50s on Hostinger Black Friday. Note: the Ads FLAC
needed ffmpeg to decode — `flac -d` failed on metadata though `flac -t` passed.

**691 "Fedora's Hidden Upgrades" — LIVE 2026-11-01 17:00 PST both feeds.**
LUP `b13bcff0-5d43-46c9-af4e-b21fd70d4c88` / adfree
`dd65a4e4-4da4-4394-bd52-0dcdbfdc6a08`. Doc https://h.docs.lol/jOSJo4utTca81tZNptDFfw.
27 public links / 32 members, 7/7 chapters both, audio verified 7/7 (LUP 2 passes,
adfree 3). Sponsors: Nebula 58s, Incogni 0s (copy reworded globally), Namecheap 0s,
Hostinger 17m35s on the new **Hostinger Black Friday** campaign (2145) so 688 keeps
its copy. 3 hosts, no guest.

**690 "The S in PHP is for Security" — LIVE 2026-10-25 13:45 PDT both feeds.**
LUP `001d7139-1aed-4d0f-9f38-91cbc11cda8b` / adfree
`0d60a306-cdba-4e2c-99c7-2880056e48b9`. Doc https://h.docs.lol/TEIVKIcUSb2KpMUS9woTkg.
(Doc late pass: Telescope de-duped; SeaGL/KSMBD/Niri/Umbriel/NetBird/meshSidecar/
OSMC/HelixNotes block added; tags grew to 71.) 43 links ×2, chapters 7/7,
3 hosts, no guest. Sponsor plan: **Nebula + Dynamic ads only, NO membership** —
Nebula 1m13s via campaign-id 2069 (/update_campaigns broken server-side, gotcha #9).
Audio verified 7/7 both feeds. Public-confirmed; timestamps read 2026-10-25T13:45:00-07:00.

## Key IDs

- Hostinger sponsor `8bfb1e79-a40f-4352-91cb-725df5f56da2`, campaign
  `94e7e1f4-80fe-4cea-a39d-d6521027f2f6` ("Hostinger AI Builder", UNPLUGGED).
- Membership: sponsor "Jupiter Signal Network Membership", campaign
  "Jupiter Party Annual Membership" (multi-campaign: pass `:campaign`
  explicitly) at `0s`.
- Previews served via `python3 -m http.server 9999` + bore tunnel; bore
  secret lives ONLY in fish history / env — opencode shells can't reuse it
  reliably (Wes launches bore himself).
