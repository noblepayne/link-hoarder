# Episode Runbook (weekly, dual-feed)

Draft status. Dual-feed pattern proven on Linux Unplugged 687.
Covers: scrape → set-show-meta → purge/add links → chapters → sponsors
(main feed only) → upload-twice-and-verify-mp3 → schedule-episode! → public-site check.

Conventions: `EP` = episode number, e.g. `687`. All REPL snippets assume
`(require '[noblepayne.fireside :as fs] '[noblepayne.link-hoarder :as lh])`.

## 0. Prerequisites

- Branch: `main` (`ep687-audio-flow` is fully merged). Work from the repo root.
- `.env` in repo root with exactly:
  ```
  FIRESIDE_BASE_URL=https://app.fireside.fm
  FIRESIDE_USER=<login email>
  FIRESIDE_SECRET=<password>
  ```
  `FIRESIDE_BASE_URL` must include the `https://` protocol or metadata writes go nowhere.
- Binaries on PATH: `curl`, `ffprobe`, `flac`, `lame` (all present on this workstation).
- Workdir `~/Downloads/workdir/` per episode carries six files (names are load-bearing):
  ```
  Linux Unplugged <EP> (Ads) Chapters.csv
  Linux Unplugged <EP> (Premium) Chapters.csv
  Linux Unplugged <EP> (Ads) Ads.csv
  Linux Unplugged <EP> (Ads).mp3         # encoded, see step 6
  Linux Unplugged <EP> (Premium).mp3
  ```
  Feed ↔ file mapping: `linuxunplugged` = `(Ads)` file, `adfree` = `(Premium)` file.
  Timings differ between the two (ad reads shift everything) — never push one
  feed's CSV to the other feed.
- **Filenames are a convention, not a guarantee.** The bundle comes from a
  human editor, and a long day shows up as naming variance: 693 arrived as
  `Linux Unplugged 693.flac` (Ads) beside `Linux Unplugged 693 (Premium).flac`,
  with no `(Ads)` suffix at all. Before encoding, `ffprobe` both FLACs and use
  the durations plus the chapter CSVs to decide which is which — the Ads cut
  is the longer one, and its chapters line up with the Ads CSV. Rename to the
  convention once identified so the rest of the run stays mechanical.
- Run tests first: `clojure -X:test`. Must be green before touching Fireside.

## 1. Scrape show notes (one scrape per feed)

### Stop markers: where each edition stops

The markdown parser slugs heading text into an `id`, so these headings are what
the scraper keys on. Two markers, because the two editions want different cut
points:

| Heading | Stops | Use for |
|---|---|---|
| `### End Show Links` | the **public** (`:scope :show`) scan only | post-show links that members should get but the public feed should not |
| `### End Links` | **both** scans (`:show` and `:all`) | trailing material that should reach no feed at all |

Neither is required — without a marker the scan runs to the end of the doc,
which is the common case. Ordering matters: put `End Show Links` before the
post-show links and `End Links` after them.

A link inside the marker heading is NOT collected — verified 2026-12-19: with
`### [End Links](https://marker.test)` the scan stops at the heading and the
link never reaches either feed. The marker works on the heading position.


```clojure
(def EP 687)
(def ADS-URL "<with-ads HedgeDoc URL — confirm per episode>")
(def ADFREE-URL "https://h.docs.lol/d81Y_BKPSaSOvgMMMk3qKw?both") ; 687 value; confirm per episode

(def data (fs/prepare-data ADS-URL "linuxunplugged"))
;; Expected: {:podcast "linuxunplugged" :guid "<ads-guid>" :episode "687"
;;            :title ... :links [...] ...}
(count (:links data))   ; 687 => 15
(:guid data)            ; 687 => "c77dd843-0a44-4dec-9439-6e7a78f340a6"

(def adfree-data
  (-> (fs/prepare-data ADFREE-URL "adfree")
      (assoc :guid "12359b43-105b-4997-926c-b5eb2d9f8b27")))
;; adfree guid is an OVERRIDE — it never comes from the doc.
```

Verify before anything is pushed:

```clojure
(lh/save-preview-rendered data) ; => file:///dev/shm/link-hoarder-rendered-<guid>.html — the shareable one
(lh/save-markdown data)         ; => file:///dev/shm/episode-links-<guid>.md — keep for the record
(str (:tags data))              ; tags look reversed here; set-show-meta un-reverses on push
```

Gate: title/description/tags/links correct in the preview. Cheap to fix here,
expensive everywhere below.

**Version every preview pull.** The four preview files are overwritten in
place, so after each refresh freeze a numbered copy and rebuild the index:

```bash
python3 scripts/version-previews.py 695     # dir defaults to /tmp/opencode/preview695
# => file:///tmp/opencode/preview695/index.html
```

Each `versions/vNNN/` holds frozen show/members HTML, both link markdown files
and `meta.json`. The index shows the title, link count and a diff from the
previous pull (title, description, tags, links added/removed, picks) — that's
how the team can tell what changed without comparing files by hand.

**Publishing the previews** (optional, public and temporary): feed-fusion's R2
bucket `feeds` is served at `feeds.jupiterbroadcasting.com`, so a GUID-named
prefix is easy for the team to open and hard to stumble onto:

```bash
./scripts/publish-previews.sh 695 <lup-guid> lup /tmp/opencode/preview695
# => https://feeds.jupiterbroadcasting.com/previews/lup/<guid>/
./scripts/prune-previews.sh 695 <lup-guid> lup                    # one episode
./scripts/prune-previews.sh --older-than 14 lup                   # bulk expiry
```

Creds come from feed-fusion's `.env` (never this repo); upload uses
`s5cmd --endpoint-url https://$R2_ACCOUNT_ID.r2.cloudflarestorage.com`, matching
`update_feed.sh`. Mutable keys get `Cache-Control: no-cache`, frozen version
keys a one-day TTL. R2 public access is a bucket setting — no ACLs and no
Access rule; treat the URL as public and prune it when the episode wraps.

**Picks contract (feed dependency).** Every pick in the `## Picks` section must
be a heading-level link whose title starts with `Pick:` (or `Bonus Pick:`,
`Double Pick:`). The feed's `jb:pick` detection keys on that prefix, so an
unprefixed pick publishes but is invisible downstream. Bullets under a pick
(repo, Flathub, references) are supporting links and stay unprefixed. One
prefixed link per pick.

```clojure
(lh/pick-audit (lh/fetch-markdown DOC-URL))
;; => {:picks ["Pick: Hex" ...] :prefixed [...] :unprefixed [] :ok? true}
```

Flag it in review when `:ok?` is false — do not push picks links without it.

### Discover guids via the episodes list (when the doc guid is stale)

Episode numbers are the Fireside slugs; guids come from the list page:

```clojure
(def c (fs/ensure-login))
(filter #(= EP (:episode_num %)) (fs/fetch-episode-ids c "linuxunplugged"))
(filter #(= EP (:episode_num %)) (fs/fetch-episode-ids c "adfree"))
;; => [{:episode_num 687 :title "Linux by Proxy" :guid "c77dd843-..."}]
```

## 2. set-show-meta on EACH episode (both feeds)

```clojure
(def c (fs/ensure-login))

(fs/set-show-meta {:client c :podcast "linuxunplugged"
                   :episode-guid (:guid data)
                   :title (:title data)
                   :description (:description data)
                   :tags (:tags data)})
(fs/set-show-meta {:client c :podcast "adfree"
                   :episode-guid (:guid adfree-data)
                   :title (:title adfree-data)
                   :description (:description adfree-data)
                   :tags (:tags adfree-data)})
```

Verify (re-read, never trust the POST status):

```clojure
;; re-scrape the edit page via set path is write-only; confirm via Fireside UI
;; episode edit page title/keywords, or via the public site after step 7.
```

### 2b. participants (hosts/guests)

Episodes default to the three regular hosts (Chris 1848, Wes 1849, Brent
2108) with no guests. New drafts sometimes carry wrong assignments — check
and fix before publishing; the audio flow preserves whatever is checked.

```clojure
;; read what's checked (labels need the label lookup; checked boxes only)
(set-participants! {:client c :podcast "linuxunplugged"
                    :episode-guid (:guid data)})
;; with guests:
(set-participants! {:client c :podcast "linuxunplugged"
                    :episode-guid (:guid data)
                    :guest-ids ["<fireside-person-id>"]})
;; => true (both fields re-read and matched before returning)
```

## 3. purge + add links (both feeds, 15 for 687)

```clojure
(fs/purge-links {:client c :podcast "linuxunplugged"
                 :episode-guid (:guid data)})
(doseq [l (:links data)]
  (fs/add-link {:client c :podcast "linuxunplugged"
                :episode-guid (:guid data)
                :title (:title l) :url (:href l) :quote (:quote l)}))

(fs/purge-links {:client c :podcast "adfree"
                 :episode-guid (:guid adfree-data)})
(doseq [l (:links adfree-data)]
  (fs/add-link {:client c :podcast "adfree"
                :episode-guid (:guid adfree-data)
                :title (:title l) :url (:href l) :quote (:quote l)}))
```

Or `fs/publish-episode` (does meta + purge + add in one call, 40–60 HTTP
requests — may time out via MCP; run the manual steps above instead):

```clojure
(fs/publish-episode ADS-URL "linuxunplugged")
(fs/publish-episode ADFREE-URL "adfree" "12359b43-105b-4997-926c-b5eb2d9f8b27")
;; => {:link-count 15 :meta-set? true :purged? true ...}
```

Known trap (proven on 687): a double sequence binding in the doseq posts every
link N times (15 links became 225). One binding only — `map-indexed` + `:let`,
no second `:when`/sequence clause.

Verify: open each feed's `/links` page in Fireside, count rows = link count.
Purge destroys hand-edits — re-running is safe for links only.
Standing rule: every doc update means a full resync (meta + links) plus
fresh previews — never assume only one part changed.

## 4. sync chapters (both feeds, per-feed CSV)

```clojure
(def work-dir "/home/wes/Downloads/workdir/")

(fs/sync-chapters {:client c :podcast "linuxunplugged"
                   :episode-guid (:guid data)
                   :chapters-file (str work-dir "Linux Unplugged 687 (Ads) Chapters.csv")})
;; => 7 chapter maps

(fs/sync-chapters {:client c :podcast "adfree"
                   :episode-guid (:guid adfree-data)
                   :chapters-file (str work-dir "Linux Unplugged 687 (Premium) Chapters.csv")})
;; => 7 chapter maps
```

`sync-chapters` only appends and **refuses** when chapters exist. To redo:

```clojure
(fs/fetch-chapter-ids c "linuxunplugged" (:guid data)) ; => [{:guid ...} ...]
(doseq [{:keys [guid]} (fs/fetch-chapter-ids c "linuxunplugged" (:guid data))]
  (fs/delete-chapter {:client c :podcast "linuxunplugged"
                      :episode-guid (:guid data) :chapter-guid guid}))
```

Verify: `fetch-chapter-ids` count == CSV data rows (687: 7 each).

## 5. sponsors — main feed ONLY, never adfree

Normal case (episode already carries recurring sponsors): update timecodes in place.
```clojure
(fs/fetch-sponsorship-ids c "linuxunplugged" (:guid data))
;; => [{:sponsor "Nebula" :campaign "Managed Nebula" ...} ...]

(fs/sync-sponsorship-times {:client c :podcast "linuxunplugged"
                            :episode-guid (:guid data)
                            :ads-file (str work-dir "Linux Unplugged 687 (Ads) Ads.csv")
                            :sponsor "Nebula"})
```

New episode with no sponsorships yet: create from the ads CSV.

```clojure
(fs/sync-sponsorships {:client c :podcast "linuxunplugged"
                       :episode-guid (:guid data)
                       :ads-file (str work-dir "Linux Unplugged 687 (Ads) Ads.csv")})
;; => {:pushed [...] :skipped ["Dynamic 1" "Dynamic 2"]}
```

`Dynamic N` rows are skipped (Fireside has no dynamic-marker field) — expected,
not an error. The Jupiter membership (`Jupiter Signal Network Membership` /
`Jupiter Party Annual Membership`) is in no CSV and must be attached by hand
— it has several campaigns, so pass `:campaign "Jupiter Party Annual
Membership"` explicitly at `0s` or the call refuses (proven on 688, which
shipped without it until caught on the public page).

### 5b. Doc-driven sponsors (preferred since 2026-10-28)

The show-notes doc carries a `#### SPONSORS` block. The scrape returns
`(:sponsors data)` as `[{:name :url :blurb :code}]`.

Plan first — this never writes, and it refuses to guess if the sponsorships
page did not parse:

```clojure
(def plan (fs/plan-sponsors {:client c :podcast "linuxunplugged"
                             :episode-guid (:guid data)
                             :sponsors (:sponsors data)
                             :timecodes {"Incogni" "21m 24s"
                                         "Namecheap" "39m 16s"}}))
;; => {:episode-guid "..." :rendered 3
;;     :actions [{:sponsor "Nebula" :campaign "Managed Nebula" :op :noop ...} ...]
;;     :unexpected [] :warnings []}
```

Read it before applying. `:op` is `:noop`, `:attach`, `:message` or
`:attach+message`; `:new-sponsor?` means the plan would CREATE a sponsor
record (irreversible, affects every future episode). `:unexpected` names
sponsors on the episode that are not in the doc.

Apply with the episode guid echoed back — a mistyped commit is refused:

```clojure
(fs/apply-plan! {:client c :podcast "linuxunplugged" :plan plan
                 :sponsors (:sponsors data)
                 :commit? (:guid data)
                 :allow-create? true})   ; only when :new-sponsor? appears
;; => {:created [{:sponsor :sponsor-id}] :messaged [{:sponsor :from :to}]
;;     :attached [{:sponsor :campaign :guid}] :noop [...] :verified true}
```

`sync-episode-sponsors!` is plan+apply in one call, same options, for when the
plan is boring.

### 5c. Two-step attach when the Ads CSV is late (preferred)

Timings are the only part of a sponsorship that needs the Ads CSV. Don't let a
late CSV hold up the rest: attach first, retime second. That also gives the
team a stable, checkable list of sponsor → campaign pairs to review while the
audio is still being cut.

1. **Attach at `0s`** with no `:timecodes` entry. The plan's `:op` should be
   `:attach` for every sponsor; check `:unexpected` and `:new-sponsor?` as
   always. If the episode uses sale copy, pin the campaign with
   `:campaign-titles` (see `sponsors/lup-694.edn`) so a shared campaign is not
   rewritten for past episodes.
2. **Have the team check** `fetch-sponsorship-ids` — name, campaign and guid
   are all visible before any timing exists. This is the point of splitting
   the steps.
3. **Retimes second**, once the Ads CSV lands, with `sync-sponsorship-times`
   once per sponsor that has a CSV row. It updates in place by sponsor name,
   never creates a duplicate, and leaves the campaign alone. Sponsors that
   only run in ART19 dynamic slots (Aura Frames, historically Incogni and
   Namecheap) may stay at `0s` — a 0s timecode is legitimate for those.

In `/tmp/data` these are two separate checks: `:sponsors` is `:ok` once all
four rows are attached, `:sponsor-times` stays `:pending` until a fixed-slot
sponsor has a non-empty timecode. A payload with `:sponsors :ok` but
`:sponsor-times :pending` is expected mid-prep, not an error.

### 5d. Embedded vs dynamic placements (how sponsor copy propagates)

Fireside campaigns are mutable and shared, so editing a campaign's message
changes **every episode that references it**, including published ones. That is
sometimes right and sometimes not, and the deciding question is not "should
this be shared?" but **where the read physically lives**.

| Placement | What it means | Editing the campaign |
|---|---|---|
| **Embedded** | The sponsor read is baked into that episode's master audio. Aura Frames, Quince, and the Hostinger reads live here. | Safe and usually desirable. The audio cannot change, so the page copy going stale is the worse outcome. Sharing the campaign is the point: when a deal ends, every page should stop advertising it. |
| **Dynamic** | ART19 inserts the read at request time; the mp3 is assembled per listener. | Dangerous. Whatever the campaign says today is what a listener hears. Do not rewrite a dynamic campaign to reflect a new deal — make a variant (or new campaign) instead. |

A sponsor can appear both ways in different episodes; judge per placement, not
per sponsor.

**Reading the hybrid signals.** `plan-sponsors` reports an action per sponsor:

- `:attach` — new row, nothing shared changes.
- `:attach+message` — the attach is fine, **but the message write hits every
  published episode using that campaign**. Check the placement before applying:
  embedded → proceed; dynamic with published attachments → stop and ask Wes.
- `:message` — same warning, with no attach.

**Retiring dynamic campaigns.** An embedded campaign is inert and can be left
alone indefinitely. A dynamic one should stop existing when the flight ends —
preferably by detaching it from still-serving episodes and deleting the
campaign, not by editing its copy, otherwise it lingers as an offer nobody
intends to honour. This policy is **not settled**; treat it as an open question
and ask, rather than inventing a default.

**Placement is not yet recorded.** The Ads CSV already distinguishes a named
sponsor row (embedded read) from a `Dynamic N` marker (dynamic insert), but
neither `/tmp/data` nor the episode EDN keeps that distinction. Until it does,
determine placement from the CSV each time and say which one you assumed.


**Three editions, two published.** LUP and ad-free **share the same links**
(`:scope :show`). The members/bootleg edition is a third thing: it gets the
extra above-the-line links (`:scope :all`) and is **not published yet**. Never
attach sponsorships to `adfree` — and the members edition is sponsor-free too.

| Edition | Links | Sponsors | Published |
|---|---|---|---|
| LUP (`linuxunplugged`) | `:scope :show` | yes, main only | yes |
| Ad-free (`adfree`) | `:scope :show` (same as LUP) | no | yes |
| Members | `:scope :all` | no | no |

Preview the members edition with `(assoc members :sponsors [])` for review
only; do not sync its links to `adfree`.

**Per-episode copy that must not be shared.** Sponsor copy is campaign-level
(a sponsorship row has no message of its own). If the doc carries copy that
should apply to this episode only, give it its own campaign and map it, or the
plan's `:message` op will rewrite the sponsor's shared campaign — and every
past episode using it:

```clojure
(fs/create-campaign! {:client c :podcast "linuxunplugged"
                      :sponsor-id "736e7e47-66ec-4ca1-b25e-d1873983129e"
                      :title "Hostinger Black Friday" :url "https://hostinger.com/UNPLUGGED"
                      :promo-code "UNPLUGGED" :message "<episode-only copy>"})
;; then plan/apply with :campaign-titles {"Hostinger" "Hostinger Black Friday"}
```

Safety properties worth knowing:

- `read-sponsorships` refuses to report zero unless it positively saw the
  page (new-sponsorship link present, and accordion items rendered == parsed).
  An expired session or markup change throws instead of looking empty — that
  is the guard against re-attaching everything.
- `apply-plan!` takes the episode lock and re-reads after writes. A POST that
  committed and then threw counts as success, so a retry cannot duplicate.
- Attach is keyed on (sponsor, campaign): a campaign change plans an
  `:attach`, not a silent no-op.
- Rollback: `(fs/delete-sponsorship! {:client c :podcast "linuxunplugged"
  :episode-guid g :sponsorship-guid guid})` removes one row and verifies it is
  gone. Use the guid from `:attached` / `fetch-sponsorship-ids`. A duplicate
  *sponsor record* is still a manual Fireside fix — the readback gives you
  `:sponsor-id` so you can tell them apart.

New sponsor onboarding (proven twice: Connecten on 687, Hostinger on 688)
is one call — decide the five values from the transcript read + the doc,
then run it. Title must exactly equal the Ads CSV `name`; message is
website copy for readers (third person, no em dashes), never the ad read:

```clojure
(fs/onboard-sponsor! {:client c :podcast "linuxunplugged"
                      :title "Hostinger" :url "https://hostinger.com/unplugged"
                      :campaign-title "Hostinger AI Builder" :promo-code "UNPLUGGED"
                      :message "<third-person web copy with URL + offer>"})
;; => {:sponsor ... :campaign ... :sponsor-guid ... :created? true}
;; already exists => {:sponsor ... :sponsor-guid ... :created? false}, untouched
```

Then attach it with `sync-sponsorships` (now idempotent — re-runs skip
attached rows instead of duplicating). Full procedure in GUIDE.md
"Adding a brand-new sponsor".

Verify: `fetch-sponsorship-ids` shows each sponsor with the CSV's start
timecode in words (`00:00:59` → `59s`), PLUS the Jupiter membership at `0s`
— check all three on the public page's sponsors section, not just the CSV rows.

## 6. upload-and-verify-mp3 (per feed, last)

Encode first (no WAVs/MP3s kept in workdir — disk routinely at 95%):

```bash
cd ~/Downloads/workdir
flac -d 'Linux Unplugged <EP> (Ads).flac' 'Linux Unplugged <EP> (Premium).flac'
# The two encodes are independent — run together (~7 min saved, measured 687).
lame -m j --lowpass 20.5 -q 0 -b 128 --tn <EP> 'Linux Unplugged <EP> (Ads).wav' &
lame -m j --lowpass 20.5 -q 0 -b 128 --tn <EP> 'Linux Unplugged <EP> (Premium).wav' &
wait
```

`--tn` must equal the episode number (ID3 track number). Then:

```clojure
(fs/upload-twice-and-verify-mp3 {:client c :podcast "linuxunplugged"
                           :episode-guid (:guid data)
                           :mp3-path (str work-dir "Linux Unplugged 687 (Ads).mp3")
                           :chapters-file (str work-dir "Linux Unplugged 687 (Ads) Chapters.csv")})
;; => {:status {... :url "https://...mp3"} :report {:chapters 7 :verified true}}

(fs/upload-twice-and-verify-mp3 {:client c :podcast "adfree"
                           :episode-guid (:guid adfree-data)
                           :mp3-path (str work-dir "Linux Unplugged 687 (Premium).mp3")
                           :chapters-file (str work-dir "Linux Unplugged 687 (Premium) Chapters.csv")})
```

What it does: S3 presign → upload → attach → poll `check_mp3_status` →
download processed bytes → ffprobe chapter compare (count + trimmed-title +
start within 2.0s). Chapters must already be on the episode — Fireside embeds
them at processing time. Always at least two passes: the first processing of
fresh audio repeatedly comes back without embedded chapters (688 needed two,
689 needed three). Keep re-attaching until `:report {:verified true}`.

Verify: `:report {:verified true}`. Independently:

```clojure
(fs/mp3-status {:client c :podcast "linuxunplugged" :episode-guid (:guid data)})
;; => {:processing false :url "https://..." :download-url ... :error false ...}
```

## 7. publish via schedule-episode!

LUP convention is publish-immediately: status `:public`, `publish-at` snapped
DOWN to the quarter-hour, Pacific wall-clock, 24h hour + 15-min-step minutes.
Other shows may pass a future slot.

```clojure
;; LUP go-live: e.g. show ends 13:07 Pacific → [2026 10 4 13 0]
(fs/schedule-episode! {:client c :podcast "linuxunplugged"
                       :episode-guid (:guid data)
                       :status :public :publish-at [2026 10 4 13 0]})
(fs/schedule-episode! {:client c :podcast "adfree"
                       :episode-guid (:guid adfree-data)
                       :status :public :publish-at [2026 10 4 13 0]})
;; => true (each field re-read and matched before returning)
```

Validation is strict: unknown status throws; minutes must be exactly
0/15/30/45 (never rounded). 687 sat at Private on both feeds until the
2026-10-04 go-live (21:15 PT), when both flipped to `:public`.

## 7b. Staging record (`/tmp/data`) — build it, then check it

The payload feed-fusion reads is produced by a repo command, never by a
hand-edited script. It writes a durable record plus the `/tmp/data` copy:

```bash
clojure -M -m noblepayne.stage \
  --episode 699 \
  --doc https://h.docs.lol/<doc> \
  --lup-guid <guid> --adfree-guid <guid> \
  --ads-csv       "…/Linux Unplugged 699 (Ads) Ads.csv" \
  --chapters-lup  "…/Linux Unplugged 699 (Ads) Chapters.csv" \
  --chapters-adfree "…/Linux Unplugged 699 (Premium) Chapters.csv"
# => feed-fusion/staging/lup/699.edn  +  /tmp/data
```

**Paths are checked against `--episode`.** A CSV whose filename carries a
different number is refused before anything is read. That guard exists because
698's Ads CSV was once cloned into 699 and nearly retimed the sponsor read.

**If you correct an editor CSV**, do not edit it silently. Pass the original:

```bash
  --chapters-lup-source "…/Linux Unplugged 699 (Ads) Chapters.csv" \
  --override-note "why the pushed value differs"
```

The deviation is derived into `:provenance,:overrides` with the source row
quoted, so the record explains itself to whoever reads it next.

**Check before trusting an old record** (it exits non-zero on drift):

```bash
clojure -M -m noblepayne.stage --check feed-fusion/staging/lup/699.edn
# => no drift: … matches the feed
```

It compares chapter titles and times, link counts and published state against
the live feed. A record that disagrees with Fireside is stale, not authoritative
— rebuild it.

Every record carries `:provenance`: generator repo + sha, doc hash, per-input
sha256, live feed status, and the override list. `feed-fusion/staging/README.md`
documents the schema.

## 8. Verification gates (after EVERY step)

- Never trust a 302. Every write fn re-reads (`attach-mp3!`, `schedule-episode!`,
  `await-fields!` retry up to 12×5s — reads can race the commit across
  Fireside backends). If your own check is a bare POST status, re-read the page.
- Expired session redirects to `/login` served as **200**. `fetch-page!` throws
  on it; raw `http/request` does not. On `Not logged in` — `ensure-login` again.
- Public-site check per feed: `linuxunplugged.com/<n>`, `adfree.fireside.fm/<n>` —
  title, duration, download size, links, sponsors all present and correct.
- Link count == scrape count on both feeds. Chapter count == CSV rows on both
  feeds. Sponsors present on main, absent on adfree.

## Rollback / retry

- Episode lock: `/tmp/opencode/episode-<guid>.lock`. `upload-and-verify-mp3`
  holds it for the whole run; a second run for the same guid refuses with
  `already running` + lock age. Remove by hand only when no run is active.
  Never auto-steal.
- `mp3-status` failure shape: `{:processing false :error true
  :error-message "CarrierWave::DownloadError: ..." :url nil}`. Act on
  `:error-message`, not on `:url` alone (`processing=false` + no url also means
  "job not started yet" — `await-processed` keeps polling up to 1h).
- On processing `error:true`: fix the cause (usually a dead temp URL), then
  re-run `upload-and-verify-mp3` — attach is idempotent, processing restarts.
- Temp-URL expiry: S3 temp URLs go stale. Never reuse a staged
  `mp3_upload_url` across sessions; always S3-upload fresh, then attach.
  On verify failure after new audio went live, `upload-and-verify-mp3`
  best-effort restores the pre-run temp url, then rethrows.
- Chapters duplicated (ran with `:force? true` by mistake): delete-all via the
  `fetch-chapter-ids`/`delete-chapter` loop in step 4, re-sync once.
- Links: purge + re-add is safe (destroys hand-edits, nothing else).

## 9. Cleanup and archive (after the episode ships)

The workdir is staging, not storage. Once both feeds are published and the
public pages verify, the episode's masters go off-box and the staging area
returns to empty. Until this runs, the masters exist on exactly one disk.

**Order matters.** Each step deletes something the next step depends on, so do
them top to bottom.

0. **`download.zip`** — the editor's bundle may still be in `~/Downloads`.
   Extract it before anything else, then prove it is a duplicate before
   deleting it:

   ```bash
   cd ~/Downloads && unzip -o download.zip -d workdir/
   for f in <extracted names>; do
     a=$(sha256sum "workdir/$f" | cut -d' ' -f1)
     b=$(unzip -p download.zip "$f" | sha256sum | cut -d' ' -f1)
     [ "$a" = "$b" ] && echo "MATCH $f" || echo "DIFF $f"
   done
   ```

   Every line must read MATCH. Any DIFF means the zip is not a pure duplicate —
   stop and investigate.

   **Deleting the zip can wait.** If the archive in step 1 has already run (its
   script deletes the local masters), the extracted files are gone and the
   comparison above is no longer possible. Compare the zip against the
   **receipt** instead — same check, stronger reference, and it proves the zip
   duplicates what is off-box rather than merely duplicating itself:

   ```bash
   cd ~/Downloads && python3 - <<'PY'
   import hashlib, json, zipfile
   r = json.load(open("~/src/feed-fusion/archive/lup/EP.json"))  # expand ~ yourself
   z = zipfile.ZipFile("download.zip")
   ok = True
   for f in r["files"]:
       h = hashlib.sha256()
       with z.open(f["name"]) as fh:
           for c in iter(lambda: fh.read(1 << 20), b""): h.update(c)
       m = h.hexdigest() == f["sha256"]
       print(("MATCH " if m else "DIFF  ") + f["name"]); ok = ok and m
   print("safe to delete" if ok else "DO NOT DELETE")
   PY
   ```

   Either way, only delete after every line reads MATCH and the receipt exists.

1. **Archive the masters** — this is the step that gets the FLACs and CSVs off
   the laptop:

   ```bash
   cd ~/src/feed-fusion        # the archive tooling lives here, not in link-hoarder
   ./scripts/archive-episode.sh EP lup            # add --dry-run to preview
   ./scripts/verify-archive.sh EP lup             # manifest check
   ./scripts/verify-archive.sh EP lup --full      # pull back and hash (slow)
   ```

   `archive-episode.sh` stages the FLACs + CSVs into `workdir/done/<EP>/`,
   writes `manifest.sha256` + `manifest.json`, rsyncs to
   `<ARCHIVE_REMOTE>/<show>/<EP>/`, verifies the remote bytes, and only then
   deletes the local copies and writes the receipt to
   `feed-fusion/archive/<show>/<EP>.{json,sha256}`. Failure at any point leaves
   the staging dir intact and the run is resumable.

   The remote is a restricted rsync.net shell — no redirects, no `sha256sum` —
   so verification uses rsync's own `--checksum` dry run over the wire.

2. **Receipt** — commit it; it is the independent record of what was archived,
   where, and with which hashes:

   ```bash
   cd ~/src/feed-fusion && git add archive/lup/EP.json archive/lup/EP.sha256
   ```

3. **MP3s** — derived from the FLACs and already uploaded and chapter-verified
   on both feeds, so they are disposable once the receipt exists:

   ```bash
   rm ~/Downloads/workdir/"Linux Unplugged EP (Ads).mp3" \
      ~/Downloads/workdir/"Linux Unplugged EP (Premium).mp3"
   ```

4. **Confirm empty** — `workdir/done/` should be empty (the script removes its
   own staging dir) and `~/Downloads/workdir/` should hold no `EP` files.

**What must NOT be deleted**

- The FLACs before the archive in step 1 verifies. They are the only copy of
  the master.
- Anything in `done/` while a run has failed; that is the resumable state.
- Old episode directories (`ep690/`, `ep691/`) — those are transcription/merge
  working sets with no archive elsewhere; triage them separately, not as part of
  this routine.

**Known variance.** The bundle is hand-made by the editor, so filenames drift
(693 arrived with the Ads cut named `Linux Unplugged 693.flac`, no `(Ads)`
suffix). `ffprobe` both FLACs before encoding and treat the longer one as Ads,
confirming against the chapter CSVs — do not trust the filename. The same
applies to sponsor names in the Ads CSV: 694 and 696 both said `Aura` for
`Aura Frames`, which `sync-sponsorship-times` cannot bridge, so that one is
retimed by sponsorship guid.

## Timing expectations

- Scrape + meta + links per feed: ~1–3 min (publish-episode = 40–60 HTTP requests).
- Chapters per feed: ~1 min (7 POSTs + reads).
- Sponsors: seconds per sponsor.
- MP3 per feed: S3 upload ~1–2 min (70+ MB), Fireside transcode ~1–5 min
  measured on 687 (`await-processed` polls every 10s, deadline 20 min).
- Full dual-feed run: ~30–60 min wall-clock, mostly waiting on transcodes.
- Schedule/publish: seconds + 12×5s verify loop worst case.

## Appendix: 687 worked example (real values)

| Item | Value |
|---|---|
| Title | Linux by Proxy |
| EP | 687 |
| ADFREE-URL | https://h.docs.lol/d81Y_BKPSaSOvgMMMk3qKw?both (687 used this SAME doc for both feeds; the adfree guid below is still an override — confirm per episode) |
| ADS-URL | same doc as ADFREE-URL for 687 — confirm per episode |
| ADS-GUID (`linuxunplugged`) | c77dd843-0a44-4dec-9439-6e7a78f340a6 |
| ADFREE-GUID (`adfree`, override) | 12359b43-105b-4997-926c-b5eb2d9f8b27 |
| Links | 15, added to both feeds |
| Ads Chapters CSV | 7 rows: Intro 00:00:00, Housekeeping 00:01:40, A Place to Call Home 00:05:05, All Your Base are Belong to Us 00:25:33, Shout-Outs 00:43:21, Picks 01:10:13, Outro 01:13:40 |
| Premium Chapters CSV | 7 rows, earlier timecodes (no ad reads): Housekeeping 00:00:59, A Place to Call Home 00:03:44, All Your Base 00:24:12, Shout-Outs 00:41:21, Picks 01:07:12, Outro 01:10:39 |
| Ads CSV | 3 rows: Nebula 00:00:59–00:02:20, Dynamic 1 (skipped), Connecten 00:42:49–00:44:22 |
| Sponsors (main feed only) | Nebula → Managed Nebula (timecode from CSV); Jupiter Signal Network Membership → Jupiter Party Annual Membership (manual, 0s); Connecten → Connecten Internet, onboarded 2026-10-04 (sponsor url https://connecteninternet.com/discount/Jupiter35, promo Jupiter35) |
| Publish | `:public`, Pacific wall-clock snapped down to quarter-hour (both feeds Private until go-live) |

Note: the older RUNBOOK.md "687: 13 links" line is stale — the publish-episode
regression comment in `fireside.clj` (15 links → 225 double-posts) and the live
run both show 15.
