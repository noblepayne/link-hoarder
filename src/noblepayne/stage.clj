(ns noblepayne.stage
  "Build and inspect the per-episode staging record.

  This replaces the `/tmp/opencode/dataNNN.clj` scratch script that used to be
  cloned and hand-edited each week. Cloning is exactly how a stale Ads CSV path
  leaked from 698 into 699 and nearly retimed a sponsor read to the wrong slot,
  so every input here is an explicit argument and every path is checked against
  the episode number before a byte is read.

  Two modes:

    build (default)  gather the doc, the editor CSVs and live Fireside state into
                     a payload, validate it, then write a durable record plus a
                     copy at /tmp/data for feed-fusion's default reader.

    --check FILE     compare an existing record against the live feed and report
                     drift. Exits non-zero when the record no longer describes
                     reality.

  Run:

    clojure -M -m noblepayne.stage --episode 700 --doc https://h.docs.lol/... \\
      --lup-guid … --adfree-guid … \\
      --ads-csv '…/Linux Unplugged 700 (Ads) Ads.csv' \\
      --chapters-lup '…/Linux Unplugged 700 (Ads) Chapters.csv' \\
      --chapters-adfree '…/Linux Unplugged 700 (Premium) Chapters.csv'

  When a chapter CSV had to be corrected by hand, pass the editor's original as
  --chapters-lup-source as well. The deviation is then recorded in
  :provenance,:overrides with the original row quoted, instead of silently
  becoming the record."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [hato.client :as http]
            [noblepayne.fireside :as fs]
            [noblepayne.link-hoarder :as lh]
            [noblepayne.payload :as payload])
  (:gen-class))

;; ---------------------------------------------------------------- arguments

(def ^:private value-flags
  {"--episode"             :episode
   "--doc"                 :doc
   "--lup-guid"            :lup-guid
   "--adfree-guid"         :adfree-guid
   "--ads-csv"             :ads-csv
   "--chapters-lup"        :chapters-lup
   "--chapters-adfree"     :chapters-adfree
   "--chapters-lup-source" :chapters-lup-source
   "--show"                :show
   "--out"                 :out
   "--copy-to"             :copy-to
   "--previews"            :previews
   "--pin"                 :pin
   "--override-note"       :override-note
   "--check"               :check
   "--repo"                :repo})

(def lup-podcast "linuxunplugged")
(def adfree-podcast "adfree")

(def ^:private switch-flags
  {"--allow-mismatch" :allow-mismatch?
   "--no-write"       :no-write?
   "--quiet"          :quiet?
   "--help"           :help?})

(defn parse-args
  "Parse argv into an option map. Unknown flags throw rather than being ignored:
  a silently dropped --chapters-lup would build a record from the wrong file."
  [args]
  (loop [xs (seq args) opts {:show "lup" :copy-to "/tmp/data" :pins []}]
    (if-not xs
      opts
      (let [a (first xs)]
        (cond
          (contains? switch-flags a)
          (recur (next xs) (assoc opts (switch-flags a) true))

          (contains? value-flags a)
          (let [v (second xs)]
            (when (nil? v)
              (throw (ex-info (str "missing value for " a) {:flag a})))
            (if (= a "--pin")
              (let [[sponsor campaign] (str/split v #"=" 2)]
                (recur (nnext xs)
                       (update opts :pins conj [sponsor (or campaign sponsor)])))
              (recur (nnext xs) (assoc opts (value-flags a) v))))

          :else
          (throw (ex-info (str "unknown argument: " a) {:arg a})))))))

(defn- as-long [x]
  (cond (number? x) x
        (string? x) (Long/parseLong (str/trim x))
        :else (throw (ex-info "episode must be a number" {:episode x}))))

(defn episode-problems
  "Every reason the given paths look like they belong to a different episode.

  This is the cheap guard for the failure that actually happened: a 698 Ads CSV
  passed in for 699, silently retiming Nebula from 28.99s to 38s. A filename
  containing the wrong episode number is the one signal available before reading.

  Returns a vector of {:flag :path :episode} maps; empty means no objection."
  [opts episode]
  (let [checks [["--ads-csv" (:ads-csv opts)]
                ["--chapters-lup" (:chapters-lup opts)]
                ["--chapters-adfree" (:chapters-adfree opts)]
                ["--chapters-lup-source" (:chapters-lup-source opts)]]]
    (into []
          (keep (fn [[flag path]]
                  (when (and path
                             (not (str/includes? (str (io/file path)) (str episode))))
                    {:flag flag :path path :episode episode})))
          checks)))

;; ------------------------------------------------------------------- inputs

(defn sha256-bytes [^bytes bs]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") bs)]
    (apply str (map #(format "%02x" %) d))))

(defn sha256-file [f]
  (when (and f (.exists (io/file f)))
    (sha256-bytes (java.nio.file.Files/readAllBytes (.toPath (io/file f))))))

(defn sha256-str [s] (sha256-bytes (.getBytes (str s) "UTF-8")))

(defn repo-sha [dir]
  (try (str/trim (:out (shell/sh "git" "-C" dir "rev-parse" "--short" "HEAD")))
       (catch Exception _ "unknown")))

(defn load-ad-slots
  "The Ads CSV rows verbatim.

  Kept as its own record because the doc/Fireside path only ever carried named
  sponsor timecodes, so `Dynamic N` markers - where ART19 injects - vanished
  from every artifact."
  [path]
  (if-not (.exists (io/file path))
    []
    (let [lines (->> (str/split-lines (slurp path)) (remove str/blank?))]
      (if (< (count lines) 2)
        []
        (mapv (fn [line]
                (let [[num ss es stc etc nm] (str/split line #"," -1)]
                  {:number (parse-long num)
                   :name (str/trim nm)
                   :start-seconds (parse-double ss)
                   :end-seconds (parse-double es)
                   :start-timecode stc
                   :end-timecode etc}))
              (rest lines))))))

(defn csv-chapters [path]
  (try
    (mapv (fn [r] {:name (:name r)
                   :timecode (:timecode r)
                   :start-seconds (:position-seconds r)})
          (fs/load-chapters-csv path))
    (catch Exception _ [])))

(defn chapter-overrides
  "Overrides describing how the pushed chapters differ from the editor's source.

  Derived rather than declared: if the source CSV is supplied and disagrees, the
  record says so, with the original row quoted. A hand-corrected chapter that is
  not explained in :overrides is the exact thing this process is meant to stop."
  [source-rows pushed-rows]
  (let [n (min (count source-rows) (count pushed-rows))]
    (into []
          (keep (fn [i]
                  (let [s (nth source-rows i) p (nth pushed-rows i)
                        moved? (not= (double (:start-seconds s))
                                     (double (:start-seconds p)))
                        renamed? (not= (:name s) (:name p))]
                    (when (or moved? renamed?)
                      {:field (format "chapters.lup[%d] (%s)" i (:name p))
                       :from (:start-seconds s)
                       :to (:start-seconds p)
                       :source (format "%s,%s,%s,%s"
                                       (:number s) (:position-seconds s)
                                       (:timecode s) (:name s))
                       :reason "pushed value differs from the editor's source CSV"}))))
          (range n))))

(defn words->seconds
  "Parse Fireside's rendered chapter time (\"1 hour 1 minute 56 seconds\") back to
  seconds, so record-vs-feed comparison is numeric and not string-shaped."
  [s]
  (reduce (fn [acc [_ n unit]]
            (+ acc (* (Long/parseLong n)
                      (case unit "hour" 3600 "minute" 60 "second" 1 0))))
          0
          (re-seq #"(\d+)\s+(hour|minute|second)" (str s))))

;; -------------------------------------------------------------- gathering

(defn- safe [f]
  (try (f) (catch Exception e {:error (.getMessage e)})))

(defn read-or-fail
  "Read from Fireside, or abort.

  A swallowed read once turned a fully staged episode into a `:preliminary`
  payload with no links, audio or sponsors, and then wrote it over a correct
  record. A loud failure costs a rerun; a quiet one costs trust in every record."
  [what f]
  (try (f)
       (catch Exception e
         (throw (ex-info (str "could not read " what " from Fireside: " (.getMessage e))
                         {:read what} e)))))

(defn enrich-sponsor [client pins s]
  (let [sid (safe #(fs/sponsor-guid-by-title {:client client
                                              :podcast lup-podcast
                                              :title (:name s)}))
        camps (when (string? sid) (safe #(fs/campaigns-by-sponsor client lup-podcast sid)))
        want (get pins (:name s))
        [cid ctitle] (or (when want (first (filter #(= want (val %)) camps)))
                         (first camps))]
    {:name (:name s) :url (:url s) :blurb (:blurb s) :code (:code s)
     :timecode nil :sponsor-id (when (string? sid) sid)
     :campaign ctitle :campaign-id cid :campaign-numeric-id nil :live-message nil}))

(defn audio-state [s]
  (cond (:error s) :unknown
        (:processing s) :processing
        (:url s) :verified
        :else :pending))

(defn previews-bundle
  "Render the four preview artifacts for a scrape and rebuild the version index.
  Script in, paths out; no knowledge of Fireside."
  [show members dir episode]
  (.mkdirs (io/file dir))
  (spit (str dir "link-hoarder-rendered-ep" episode ".html") (lh/preview-rendered show))
  (spit (str dir "link-hoarder-rendered-ep" episode "-members.html") (lh/preview-rendered members))
  (spit (str dir "episode-links-ep" episode ".md") (lh/preview-markdown show :episode))
  (spit (str dir "episode-links-ep" episode "-members.md") (lh/preview-markdown members :episode))
  (:out (shell/sh "python3"
                  "scripts/version-previews.py"
                  (str episode) dir)))

;; ------------------------------------------------------------------- build

(defn gather
  "Read every input once and return the payload map, with :provenance attached.

  One scrape feeds the payload and the previews: separate scrapes have let the
  doc change mid-run (38 -> 39 links, 82 -> 83 tags) and the artifacts disagree."
  [opts client]
  (let [episode (as-long (:episode opts))
        show-slug (or (:show opts) "lup")
        doc (:doc opts)
        md (lh/fetch-markdown doc)
        show (lh/parse-data-from-markdown md {:scope :show})
        members (lh/parse-data-from-markdown md {:scope :all})
        pins (into {} (:pins opts))
        sponsors (mapv #(enrich-sponsor client pins %) (:sponsors show))
        tags (->> (str/split (str (:tags show)) #",") (map str/trim) (remove str/blank?) vec)
        lm (fn [ls] (mapv (fn [l] {:title (:title l) :url (:href l) :quote (:quote l)}) ls))
        ad-slots (load-ad-slots (:ads-csv opts))
        chap-lup (csv-chapters (:chapters-lup opts))
        chap-adf (csv-chapters (:chapters-adfree opts))
        sched-lup (read-or-fail "the LUP schedule" #(fs/episode-schedule client lup-podcast (:lup-guid opts)))
        sched-adf (read-or-fail "the ad-free schedule" #(fs/episode-schedule client adfree-podcast (:adfree-guid opts)))
        published {:lup (= :public (:status sched-lup))
                   :adfree (= :public (:status sched-adf))}
        spons (read-or-fail "sponsorships" #(fs/fetch-sponsorship-ids client lup-podcast (:lup-guid opts)))
        by-name (if (vector? spons) (into {} (map (juxt :sponsor identity) spons)) {})
        sponsors* (mapv (fn [s] (if-let [r (get by-name (:name s))]
                                  (assoc s :campaign (:campaign r)
                                         :timecode (:timecode_str r))
                                  s))
                        sponsors)
        mp3-lup (read-or-fail "the LUP mp3 status" #(fs/mp3-status {:client client :podcast lup-podcast
                                                                    :episode-guid (:lup-guid opts)}))
        mp3-adf (read-or-fail "the ad-free mp3 status" #(fs/mp3-status {:client client :podcast adfree-podcast
                                                                        :episode-guid (:adfree-guid opts)}))
        audio {:lup {:status (audio-state mp3-lup)}
               :adfree {:status (audio-state mp3-adf)}}
        source-rows (when (:chapters-lup-source opts)
                      (csv-chapters (:chapters-lup-source opts)))
        overrides (if source-rows
                    (mapv (fn [o] (if-let [note (:override-note opts)]
                                    (assoc o :reason note)
                                    o))
                          (chapter-overrides source-rows chap-lup))
                    [])
        _ (when (:previews opts)
            (println "previews:"
                     (previews-bundle show members (:previews opts) episode)))
        payload (payload/build
                 {:episode episode
                  :show (str/upper-case show-slug)
                  :doc doc
                  :lup-guid (:lup-guid opts)
                  :adfree-guid (:adfree-guid opts)
                  :title (:title show)
                  :description (:description show)
                  :tags tags
                  :links (lm (:links show))
                  :links-members (lm (:links members))
                  :ad-slots ad-slots
                  :sponsors sponsors*
                  :guests (mapv #(select-keys % [:name :href :img :bio]) (:guests show))
                  :sponsorships (if (vector? spons)
                                  (mapv (fn [r] {:sponsor (:sponsor r)
                                                 :campaign (:campaign r)
                                                 :guid (:guid r)
                                                 :timecode (:timecode_str r)})
                                        spons)
                                  [])
                  :chapters {:lup (vec chap-lup) :adfree (vec chap-adf)}
                  :audio audio
                  :doc-count (count (:links show))
                  :feed-lup (read-or-fail "the LUP link count" #(fs/fetch-link-count {:client client
                                                                                      :podcast lup-podcast
                                                                                      :episode-guid (:lup-guid opts)}))
                  :feed-adfree (read-or-fail "the ad-free link count" #(fs/fetch-link-count {:client client
                                                                                             :podcast adfree-podcast
                                                                                             :episode-guid (:adfree-guid opts)}))
                  :doc-sponsors (count (:sponsors show))
                  :ads-csv? (.exists (io/file (:ads-csv opts)))
                  :named-slots (->> ad-slots (map :name)
                                    (remove #(str/starts-with? % "Dynamic")) vec)
                  :doc-preview-version nil
                  :published published})
        provenance {:generated-at (str (java.time.OffsetDateTime/now
                                        (java.time.ZoneId/of "America/Los_Angeles")))
                    :generator {:repo "link-hoarder"
                                :sha (repo-sha (or (:repo opts) "."))
                                :fn "noblepayne.stage/gather"}
                    :doc {:url doc :sha256 (sha256-str md)}
                    :feeds {:lup (select-keys sched-lup [:status :publish-at])
                            :adfree (select-keys sched-adf [:status :publish-at])}
                    :inputs (cond-> {:ads-csv {:path (:ads-csv opts)
                                               :sha256 (sha256-file (:ads-csv opts))}
                                     :chapters-lup {:path (:chapters-lup opts)
                                                    :sha256 (sha256-file (:chapters-lup opts))}
                                     :chapters-adfree {:path (:chapters-adfree opts)
                                                       :sha256 (sha256-file (:chapters-adfree opts))}}
                              (:chapters-lup-source opts)
                              (assoc :chapters-lup-source
                                     {:path (:chapters-lup-source opts)
                                      :sha256 (sha256-file (:chapters-lup-source opts))}))
                    :overrides overrides}]
    (assoc payload :provenance provenance)))

;; ------------------------------------------------------------------- drift

(defn feed-chapters
  "Chapters as the feed renders them: [{:note \"Intro\" :timecode \"0 seconds\"}]."
  [client podcast episode-guid]
  (let [url (str/join "/" [fs/FIRESIDE-BASE-URL "podcasts" podcast
                           "episodes" episode-guid "chapters"])
        html (:body (http/get url {:http-client client}))]
    (into []
          (keep (fn [[_ row]]
                  (when (re-find #"chapters/" row)
                    (let [cells (->> (str/split row #"<td[^>]*>")
                                     (drop 1)
                                     (mapv #(-> % (str/replace #"(?s)<[^>]*>" "") str/trim)))]
                      {:timecode (nth cells 1 nil) :note (last cells)}))))
          (re-seq #"(?s)(<tr[^>]*>.*?</tr>)" html))))

(defn drift
  "Compare a record against the live feed. Returns a vector of human-readable
  differences; empty means the record still describes reality."
  [client record]
  (let [lup (:guid record)
        adfree (:adfree-guid record)
        pairs [["lup" lup-podcast lup] [adfree-podcast adfree-podcast adfree]]
        chapter-drift
        (fn [k pod guid]
          (let [expected (get-in record [:chapters (keyword k)])
                actual (feed-chapters client pod guid)]
            (cond
              (not= (count expected) (count actual))
              [(format "%s: record has %d chapters, feed has %d"
                       k (count expected) (count actual))]

              :else
              (into []
                    (keep (fn [i]
                            (let [e (nth expected i) a (nth actual i)
                                  es (double (:start-seconds e))
                                  as (double (words->seconds (:timecode a)))
                                  ;; Fireside renders whole seconds by truncation
                                  ;; (4254.94 -> "1 hour 10 minutes 54 seconds"),
                                  ;; so floor before comparing.
                                  ef (double (long (Math/floor es)))]
                              (when (or (not= (:name e) (:note a))
                                        (not= ef as))
                                (format "%s chapter %d: record %s @%.2fs, feed %s @%.2fs"
                                        k (inc i) (:name e) es (:note a) as)))))
                    (range (count expected))))))
        link-drift
        (fn [k pod guid]
          ;; both feeds carry the same :scope :show set
          (let [expected (count (:links record))
                actual (read-or-fail "a link count" #(fs/fetch-link-count
                                                      {:client client :podcast pod
                                                       :episode-guid guid}))]
            (when (and (number? actual) (not= expected actual))
              [(format "%s: record has %d links, feed has %d" k expected actual)])))
        published-drift
        (into []
              (keep (fn [[k pod guid]]
                      (let [status (:status (fs/episode-schedule client pod guid))
                            expected (get (:published record) (keyword k))]
                        (when (not= (true? expected) (= :public status))
                          [(format "%s: record published=%s, feed status=%s"
                                   k expected status)]))))
              pairs)]
    (vec (concat (mapcat (fn [[k pod guid]] (chapter-drift k pod guid)) pairs)
                 (mapcat (fn [[k pod guid]] (link-drift k pod guid)) pairs)
                 published-drift))))

;; -------------------------------------------------------------------- main

(defn- usage []
  (println "usage: clojure -M -m noblepayne.stage --episode N --doc URL \\")
  (println "         --lup-guid G --adfree-guid G \\")
  (println "         --ads-csv PATH --chapters-lup PATH --chapters-adfree PATH")
  (println "       optional: --chapters-lup-source PATH  (records deviations as overrides)")
  (println "                 --pin Sponsor=Campaign (repeatable)")
  (println "                 --override-note TEXT  (why the pushed chapters differ)")
  (println "                 --out PATH  --copy-to PATH  --previews DIR")
  (println "                 --allow-mismatch  --no-write  --quiet")
  (println "                 --check PATH   (drift check instead of build)"))

(defn- check-mode
  "Compare a record against the live feed. Returns an exit code."
  [opts]
  (let [record (edn/read-string (slurp (:check opts)))
        problems (drift (fs/ensure-login) record)]
    (if (empty? problems)
      (do (println "no drift:" (:check opts) "matches the feed") 0)
      (do (binding [*out* *err*]
            (println "DRIFT:" (:check opts) "no longer matches the feed")
            (doseq [p problems] (println "  -" p)))
          1))))

(defn- describe [result]
  (println "status :" (:status result) "| pending" (:pending result))
  (println "checks :" (pr-str (:checks result)))
  (println "counts :" {:links (count (:links result))
                       :members (count (:links-members result))
                       :tags (count (:tags result))
                       :sponsors (count (:sponsors result))})
  (println "overrides:" (count (get-in result [:provenance :overrides]))))

(defn- fail
  "Print to stderr and return the given exit code, so callers stay one shape."
  [code & lines]
  (binding [*out* *err*] (doseq [l lines] (println l)))
  code)

(defn- build-mode
  [opts episode]
  (let [missing (->> [:doc :lup-guid :adfree-guid :ads-csv
                      :chapters-lup :chapters-adfree]
                     (remove #(get opts %)))
        mismatch (when-not (:allow-mismatch? opts)
                   (episode-problems opts episode))]
    (cond
      (seq missing)
      (fail 1 (str "error: missing required arguments: "
                   (str/join ", " (map name missing))))

      (seq mismatch)
      (apply fail 1
             (concat [(str "error: input paths do not look like episode " episode)]
                     (map (fn [m] (str "  - " (:flag m) " -> " (:path m))) mismatch)
                     ["pass --allow-mismatch if the filenames genuinely differ"]))

      :else
      (let [_ (when-not (:chapters-lup-source opts)
                (binding [*out* *err*]
                  (println (str "warning: no --chapters-lup-source given. If these chapters "
                                "were corrected by hand, this record cannot say how — pass the "
                                "editor's original CSV so the deviation lands in :overrides."))))
            out (or (:out opts)
                    (str "../feed-fusion/staging/" (:show opts) "/" episode ".edn"))
            result (gather opts (fs/ensure-login))]
        (payload/validate result)
        (when-not (:no-write? opts)
          (.mkdirs (io/file (.getParent (io/file out))))
          (spit out (with-out-str (pp/pprint result)))
          (when-let [copy (:copy-to opts)]
            (spit copy (pr-str result)))
          (println "wrote:" out)
          (when (:copy-to opts) (println "wrote:" (:copy-to opts))))
        (when-not (:quiet? opts) (describe result))
        0))))

(defn run
  "Returns an exit code. Separate from -main so tests and callers can exercise it
  without terminating the JVM.

  Only argument and validation failures are caught and turned into an exit code;
  genuine bugs are left to throw, because a stack trace is the honest output."
  [args]
  (try
    (let [opts (parse-args args)]
      (cond
        (:help? opts) (do (usage) 0)
        (:check opts) (check-mode opts)
        (:episode opts) (build-mode opts (as-long (:episode opts)))
        :else (fail 1 "error: --episode is required")))
    (catch clojure.lang.ExceptionInfo e
      (let [data (ex-data e)]
        (if (:problems data)
          (apply fail 1 (concat [(str "error: " (.getMessage e))]
                                (map (fn [p] (str "  - " (:problem p))) (:problems data))))
          (fail 1 (str "error: " (.getMessage e))
                "run with --help for usage"))))))

(defn -main [& args]
  (System/exit (run args)))
