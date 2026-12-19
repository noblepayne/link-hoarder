(ns noblepayne.payload
  "Build and validate the /tmp/data staging payload.

  The payload is the handoff between link-hoarder (which scrapes the show-notes
  doc and drives Fireside) and feed-fusion (which consumes the episode record).
  Before this namespace existed the payload and its `:checks` were assembled by
  scratch scripts in /tmp, so the rules were prose that no test could fail: an
  empty chapter list could still report `:chapters :ok`.

  This namespace is pure. Callers gather the scrape, the Fireside read-back and
  the CSV rows; everything here is a calculation over those values."
  (:require [clojure.string :as str])
  (:import [java.time ZoneId ZonedDateTime]
           [java.time.format DateTimeFormatter]))

(def check-keys
  "Every section a payload reports on. `:published` is added once the episode is
  live; it is not part of the build-time set."
  [:meta :links :tags :participants :chapters :audio :sponsors :sponsor-times])

(defn placeholder?
  "True for a value that is still a template placeholder (\"...\") or blank."
  [v]
  (let [s (str/trim (str v))]
    (or (str/blank? s) (= s "..."))))

(defn meta-check
  [{:keys [title description]}]
  (if (and (not (placeholder? title)) (not (placeholder? description)))
    :ok
    :pending))

(defn links-check
  "Both feeds must carry the same count as the doc's public set."
  [{:keys [doc-count feed-lup feed-adfree]}]
  (if (and (number? feed-lup) (number? feed-adfree)
           (= feed-lup feed-adfree)
           (= feed-lup doc-count))
    :ok
    :pending))

(defn tags-check
  "The four-tag house tail alone means the episode tags have not been written
  yet: real, pushed, and incomplete — `:partial`, not `:ok`."
  [tags]
  (let [n (count tags)]
    (cond
      (> n 4) :ok
      (pos? n) :partial
      :else :pending)))

(defn chapters-check
  "Both feeds need non-empty chapter arrays of equal length, each starting at
  0.00. Counts alone were not enough: `{:count 5}` with no rows passed."
  [{:keys [lup adfree]}]
  (if (and (sequential? lup) (seq lup)
           (sequential? adfree) (seq adfree)
           (= (count lup) (count adfree))
           (zero? (double (:start-seconds (first lup))))
           (zero? (double (:start-seconds (first adfree)))))
    :ok
    :pending))

(defn audio-check
  "`mp3-status` is verified when a URL exists and no error is reported."
  [{:keys [lup adfree]}]
  (if (and (= :verified (:status lup)) (= :verified (:status adfree)))
    :ok
    :pending))

(defn sponsors-check
  "The main feed must carry at least as many sponsorships as the doc lists."
  [{:keys [sponsorships doc-sponsors]}]
  (if (>= (count sponsorships) doc-sponsors)
    :ok
    :pending))

(defn sponsor-times-check
  "Timings are ok once the Ads CSV has been read and every sponsor the CSV
  names has a timecode on its sponsorship. Sponsors that are not in the CSV are
  dynamic-only inserts and legitimately stay at 0s (runbook 5c), so they do not
  hold the payload back. Without the CSV there is nothing to check against."
  [{:keys [ads-csv? named-slots sponsorships]}]
  (if-not ads-csv?
    :pending
    (let [timed (into #{} (comp (filter #(not (str/blank? (str (:timecode %)))))
                                (map :sponsor))
                      sponsorships)
          missing (remove timed named-slots)]
      (if (empty? missing) :ok :pending))))

(defn participants-check
  [{:keys [participants-verified?]}]
  (if (false? participants-verified?) :pending :ok))

(defn checks
  "One verdict per section. Sections that depend on files not yet delivered
  stay `:pending` rather than being assumed."
  [{:keys [title description doc-count feed-lup feed-adfree tags
           participants-verified? chapters audio sponsorships doc-sponsors
           ads-csv? named-slots]}]
  {:meta (meta-check {:title title :description description})
   :links (links-check {:doc-count doc-count :feed-lup feed-lup :feed-adfree feed-adfree})
   :tags (tags-check tags)
   :participants (participants-check {:participants-verified? participants-verified?})
   :chapters (chapters-check chapters)
   :audio (audio-check audio)
   :sponsors (sponsors-check {:sponsorships sponsorships :doc-sponsors doc-sponsors})
   :sponsor-times (sponsor-times-check {:ads-csv? ads-csv?
                                        :named-slots named-slots
                                        :sponsorships sponsorships})})

(defn pending
  "Sections that are not `:ok`, in declaration order. `:partial` counts as
  pending: tags that are only the house tail are not final."
  [checks]
  (vec (for [k check-keys
             :let [v (get checks k)]
             :when (not= :ok v)]
         k)))

(defn published?
  [published]
  (and (true? (:lup published)) (true? (:adfree published))))

(defn status
  [checks published]
  (cond
    (published? published) :published
    (empty? (pending checks)) :ready
    :else :preliminary))

(defn- now-pacific []
  (.format (ZonedDateTime/now (ZoneId/of "America/Los_Angeles"))
           DateTimeFormatter/ISO_OFFSET_DATE_TIME))

(defn build
  "Assemble the payload.

  `inputs` carries the gathered values; anything this namespace computes itself
  (checks, pending, status, final?, updated-at) is ignored if supplied, so a
  caller cannot assert its own verdict."
  [inputs]
  (let [{:keys [episode show doc lup-guid adfree-guid title description tags
                links links-members ad-slots sponsors guests sponsorships
                chapters audio published doc-status doc-preview-version]}
        inputs
        published (or published {:lup false :adfree false})
        c (checks inputs)
        p (pending c)]
    (cond-> {:episode episode
             :show show
             :doc doc
             :guid lup-guid
             :lup-guid lup-guid
             :adfree-guid adfree-guid
             :title title
             :description description
             :tags (vec tags)
             :links (vec links)
             :links-members (vec links-members)
             :ad-slots (vec ad-slots)
             :sponsors (vec sponsors)
             :guests (vec guests)
             :sponsorships (vec sponsorships)
             :chapters chapters
             :audio audio
             :published published
             :checks c
             :pending p
             :status (status c published)
             :final? (published? published)
             :updated-at (now-pacific)}
      doc-status (assoc :doc-status doc-status)
      doc-preview-version (assoc :doc-preview-version doc-preview-version))))

(defn validate
  "Structural invariants. Throws ex-info listing every problem.

  Deliberately strict about the things that have gone wrong: chapters reported
  without rows, a status that disagrees with `:pending`, and a `:final?` that
  does not agree with the published flags."
  [payload]
  (let [{:keys [chapters checks published final?]} payload
        pending-sections (:pending payload)
        status (:status payload)
        pub? (published? published)
        problems
        (cond-> []
          (not (and (sequential? (:lup chapters)) (sequential? (:adfree chapters))))
          (conj {:problem "chapters must be arrays per feed, not counts"})

          (and (sequential? (:lup chapters)) (seq (:lup chapters))
               (not (number? (:start-seconds (first (:lup chapters))))))
          (conj {:problem "chapter rows need :start-seconds"})

          (not= (set (keys checks)) (set check-keys))
          (conj {:problem "checks must cover every section"
                 :missing (vec (remove (set (keys checks)) check-keys))
                 :extra (vec (remove (set check-keys) (keys checks)))})

          (not= (vec pending-sections) (pending checks))
          (conj {:problem "pending does not match checks"})

          (and (= status :ready) (seq pending-sections))
          (conj {:problem "status :ready with pending sections"})

          (and (= status :published) (not pub?))
          (conj {:problem "status :published without both feeds published"})

          (not= (boolean final?) pub?)
          (conj {:problem ":final? must agree with the published flags"
                 :final? final? :published published}))]
    (when (seq problems)
      ;; Problems go in the MESSAGE as well as the data: a stack trace should
      ;; say what is wrong without a debugger, and tests can match the message.
      (throw (ex-info (str "Payload failed validation: "
                           (str/join "; " (map :problem problems)))
                      {:problems (vec problems)})))
    true))
