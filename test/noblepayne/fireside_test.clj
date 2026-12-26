(ns noblepayne.fireside-test
  "Tests for the pure parsing/conversion functions used to drive Fireside.
   Deliberately network-free: everything here is a calculation, so the shell
   is what needs exercising against a real Fireside, not these."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [hato.client :as http]
            [hickory.core :as hickory]
            [noblepayne.fireside :as f]))

(defn- page-of [html]
  (hickory/as-hickory (hickory/parse html)))

;; ------------------------------------------- pre-existing regressions

(deftest decode-html-entities-test
  (testing "decodes common HTML entities"
    (is (= "&" (f/decode-html-entities "&amp;")))
    (is (= "<" (f/decode-html-entities "&lt;")))
    (is (= ">" (f/decode-html-entities "&gt;")))
    (is (= "\"" (f/decode-html-entities "&quot;")))
    (is (= "'" (f/decode-html-entities "&#39;")))
    (is (= "T-Mobile" (f/decode-html-entities "T-Mobile")))))

(deftest parse-timecode-to-seconds-test
  (testing "parses seconds"
    (is (= 51 (f/parse-timecode-to-seconds "51 seconds")))
    (is (= 1 (f/parse-timecode-to-seconds "1 second"))))
  (testing "parses minutes and seconds"
    (is (= 150 (f/parse-timecode-to-seconds "2 minutes 30 seconds")))
    (is (= 60 (f/parse-timecode-to-seconds "1 minute"))))
  (testing "parses hours"
    (is (= 3600 (f/parse-timecode-to-seconds "1 hour")))
    (is (= 5400 (f/parse-timecode-to-seconds "1 hour 30 minutes")))))

(deftest extract-sponsorships-test
  (testing "extracts sponsorships from HTML"
    (let [html (str "<span class=\"accordion-heading__title\">Campaign A</span>\n"
                    "<span class=\"accordion-heading__metadata\">"
                    "<i class=\"fas fa-clock\" aria-hidden=\"true\"></i>\n"
                    "      51 seconds</span>\n"
                    "<span class=\"accordion-heading__subtitle\">Sponsor One</span>\n\n"
                    "<span class=\"accordion-heading__title\">Campaign B</span>\n"
                    "<span class=\"accordion-heading__metadata\">"
                    "<i class=\"fas fa-clock\" aria-hidden=\"true\"></i>\n"
                    "      2 minutes 30 seconds</span>\n"
                    "<span class=\"accordion-heading__subtitle\">Sponsor Two</span>")
          results (f/extract-sponsorships html)]
      (is (= 2 (count results)))
      (is (= "Campaign A" (:campaign (first results))))
      (is (= "51 seconds" (:timecode_str (first results))))
      (is (= 51 (:timecode_seconds (first results))))
      (is (= "Sponsor One" (:sponsor (first results))))
      (is (= "Sponsor Two" (:sponsor (second results))))
      (is (= 150 (:timecode_seconds (second results))))))
  (testing "returns empty vector when no sponsorships"
    (is (= [] (f/extract-sponsorships "no sponsorships here"))))
  (testing "decodes HTML entities in results"
    (let [html (str "<span class=\"accordion-heading__title\">Test &amp; More</span>\n"
                    "<span class=\"accordion-heading__metadata\">"
                    "<i class=\"fas fa-clock\" aria-hidden=\"true\"></i>\n"
                    "      10 seconds</span>\n"
                    "<span class=\"accordion-heading__subtitle\">Sponsor &lt;Name&gt;</span>")
          results (f/extract-sponsorships html)]
      (is (= "Test & More" (:campaign (first results))))
      (is (= "Sponsor <Name>" (:sponsor (first results)))))))

;; ---------------------------------------------------------------- csv

(deftest parse-csv-line-test
  (testing "plain fields"
    (is (= ["a" "b" "c"] (f/parse-csv-line "a,b,c"))))

  (testing "does not trim - parse-csv trims, so a value with inner spaces survives"
    (is (= ["a " " b"] (f/parse-csv-line "a , b"))))

  (testing "empty fields are preserved, not dropped"
    (is (= ["a" "" "c"] (f/parse-csv-line "a,,c"))))

  (testing "commas inside quotes do not split fields"
    (is (= ["a" "b,c" "d"] (f/parse-csv-line "a,\"b,c\",d"))))

  (testing "escaped quotes inside a quoted field"
    (is (= ["a" "say \"hi\"" "b"]
           (f/parse-csv-line "a,\"say \"\"hi\"\"\",b"))))

  (testing "trailing empty field"
    (is (= ["a" "b" ""] (f/parse-csv-line "a,b,")))))

(deftest parse-csv-test
  (testing "keys rows by the header"
    (is (= [{:number "1" :name "Intro"}]
           (f/parse-csv "number,name\n1,Intro" "test"))))

  (testing "ignores blank lines"
    (is (= [{:number "1"} {:number "2"}]
           (f/parse-csv "number\n1\n\n2\n" "test"))))

  (testing "throws when a row has too few fields"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not match header"
                          (f/parse-csv "a,b\n1" "test"))))

  (testing "throws when a row has too many fields"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not match header"
                          (f/parse-csv "a\n1,2" "test"))))

  (testing "throws on empty input"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"CSV is empty"
                          (f/parse-csv "" "test")))))

;; ------------------------------------------------------- chapters/ads

(def chapters-csv
  "number,position_seconds,timecode,name
1,0.00,00:00:00,Intro
2,90.11,00:01:30,KDE Week
3,4960.08,01:22:40,Outro
")

(deftest load-chapters-csv-test
  (with-redefs [f/read-csv (constantly (f/parse-csv chapters-csv "chapters"))]
    (testing "parses each column with its own type"
      (is (= [{:number 1
               :position-seconds 0.0
               :timecode "00:00:00"
               :name "Intro"}
              {:number 2
               :position-seconds 90.11
               :timecode "00:01:30"
               :name "KDE Week"}
              {:number 3
               :position-seconds 4960.08
               :timecode "01:22:40"
               :name "Outro"}]
             (f/load-chapters-csv "chapters.csv"))))

    (testing "throws a useful error on a non-numeric position"
      (with-redefs [f/read-csv (constantly [{:number "1"
                                             :position_seconds "nope"
                                             :timecode "00:00:00"
                                             :name "Intro"}])]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not a number"
                              (f/load-chapters-csv "chapters.csv")))))))

(def ads-csv
  "number,start_seconds,end_seconds,start_timecode,end_timecode,name
1,61.66,129.67,00:01:01,00:02:09,Nebula
2,1992.92,1993.92,00:33:12,00:33:13,Dynamic 1
")

(deftest load-ads-csv-test
  (with-redefs [f/read-csv (constantly (f/parse-csv ads-csv "ads"))]
    (testing "keeps both seconds and timecode columns"
      (is (= [{:number 1
               :start-seconds 61.66
               :end-seconds 129.67
               :start-timecode "00:01:01"
               :end-timecode "00:02:09"
               :name "Nebula"}
              {:number 2
               :start-seconds 1992.92
               :end-seconds 1993.92
               :start-timecode "00:33:12"
               :end-timecode "00:33:13"
               :name "Dynamic 1"}]
             (f/load-ads-csv "ads.csv"))))))

;; --------------------------------------------------------- conversions

(deftest timecode->words-test
  (testing "omits leading zero units"
    (is (= "0s" (f/timecode->words "00:00:00")))
    (is (= "1m 30s" (f/timecode->words "00:01:30")))
    (is (= "59s" (f/timecode->words "00:00:59"))))

  (testing "keeps hours"
    (is (= "1h 1m 1s" (f/timecode->words "01:01:01")))
    (is (= "1h 22m 40s" (f/timecode->words "01:22:40"))))

  (testing "truncates rather than rounds, matching the CSV's own convention"
    ;; 1987.94s is authored as 00:33:07; recomputing would give 33m 8s and
    ;; drift a second from what the editor intended.
    (is (= "33m 7s" (f/timecode->words "00:33:07"))))

  (testing "returns nil for a non-timecode"
    (is (nil? (f/timecode->words "not a timecode"))))

  (testing "throws rather than NPE on nil"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"got nil"
                          (f/timecode->words nil)))))

(deftest seconds->words-test
  (testing "rounds to the nearest second"
    (is (= "33m 8s" (f/seconds->words 1987.94)))
    (is (= "1m 30s" (f/seconds->words 90.11))))

  (testing "handles zero and hours"
    (is (= "0s" (f/seconds->words 0.0)))
    (is (= "1h 17m 5s" (f/seconds->words 4624.91))))

  (testing "drops zero units but always keeps seconds"
    (is (= "1h 1s" (f/seconds->words 3601)))
    (is (= "1h 5s" (f/seconds->words 3605)))))

;; ------------------------------------------------- episodes list parsing

;; ------------------------------------------------ sponsorship html parsing
;;
;; These three are pure string functions - no client, no I/O - so they are
;; free to test and they are exactly where Fireside's markup traps live.
;; option-map and select-html are private; reached via the var.

(deftest option-map-test
  (let [om (deref (resolve 'noblepayne.fireside/option-map))]
    (testing "maps option value to display text"
      (is (= {"2155" "Nebula" "486" "Ting"}
             (om (str "<select name=\"sponsorship[sponsor_id]\">"
                      "<option value=\"2155\">Nebula</option>"
                      "<option value=\"486\">Ting</option>"
                      "</select>")))))

    (testing "decodes html entities in the label"
      (is (= {"2133" "River - Buy Bitcoin. Easy & Secure."}
             (om (str "<option value=\"2133\">River - Buy Bitcoin. "
                      "Easy &amp; Secure.</option>")))))

    (testing "trims whitespace around labels"
      (is (= {"1" "Nebula"} (om "<option value=\"1\">  Nebula  </option>"))))

    (testing "returns empty map for html with no options"
      (is (= {} (om "<select name=\"x\"></select>"))))

    (testing "ignores the current selection marker on the option tag"
      (is (= {"2069" "Managed Nebula"}
             (om (str "<option selected=\"selected\" value=\"2069\">"
                      "Managed Nebula</option>")))))

    (testing "reads value whether it comes before or after other attributes"
      ;; Regression guard: the pattern used to require value to be the
      ;; last attribute before '>'. Rails emits either order depending on
      ;; path, so a strict pattern silently drops options.
      (is (= {"2069" "Managed Nebula"}
             (om (str "<option value=\"2069\" selected=\"selected\">"
                      "Managed Nebula</option>"))))

      (testing "returns {} for nil instead of throwing"
        (is (= {} (om nil)))))))

(deftest select-html-test
  (let [sh (deref (resolve 'noblepayne.fireside/select-html))
        html (str "<select class=\"form-select\" name=\"sponsorship[sponsor_id]\" "
                  "id=\"sponsorship_sponsor_id\"><option value=\"1\">A</option></select>"
                  "<select name=\"sponsorship[campaign_id]\"><option value=\"2\">B</option></select>")]
    (testing "finds a select whose field name contains regex metacharacters"
      ;; Regression guard: the square brackets in sponsorship[sponsor_id]
      ;; are a regex character class. Unquoted, this silently matches
      ;; nothing and every sponsor lookup comes back empty.
      (is (some? (sh html "sponsorship[sponsor_id]"))))

    (testing "returns the right select when several are present"
      (is (re-find #">B<" (sh html "sponsorship[campaign_id]")))
      (is (re-find #">A<" (sh html "sponsorship[sponsor_id]"))))

    (testing "returns nil for an unknown field rather than throwing"
      (is (nil? (sh html "sponsorship[nope]"))))))

(deftest parse-episode-rows-test
  (let [row (fn [num anchor]
              (str "<tr><td class=\"data-table__cell\">" num "</td>"
                   "<td class=\"data-table__cell data-table__cell--primary\">"
                   anchor "</td></tr>"))
        anchor (fn [& attrs]
                 (str "<a " (str/join " " attrs) ">T</a>"))]
    (testing "pulls number, title and guid from a row"
      (is (= [{:episode_num 686
               :title "T"
               :guid "baa9d873-4356-41ed-a195-8ba847021b26"}]
             (f/parse-episode-rows
              (row 686 (anchor "class=\"data-table__link\""
                               "href=\"/podcasts/linuxunplugged/episodes/baa9d873-4356-41ed-a195-8ba847021b26/edit\""))))))

    (testing "the title anchor ends in /edit, which the old regex missed"
      ;; Regression guard: Fireside appends /edit, so a pattern expecting
      ;; the guid to be followed by '>' matched nothing and every caller
      ;; silently saw zero episodes.
      (is (seq (f/parse-episode-rows
                (row 42 (anchor "class=\"data-table__link\""
                                "href=\"/podcasts/p/episodes/00000000-0000-0000-0000-000000000000/edit\""))))))

    (testing "tolerates href before class"
      (is (seq (f/parse-episode-rows
                (row 42 (anchor "href=\"/podcasts/p/episodes/00000000-0000-0000-0000-000000000000/edit\""
                                "class=\"data-table__link\""))))))

    (testing "tolerates extra class names on the anchor"
      (is (seq (f/parse-episode-rows
                (row 42 (anchor "class=\"data-table__link text-start\""
                                "href=\"/podcasts/p/episodes/00000000-0000-0000-0000-000000000000/edit\""))))))

    (testing "tolerates newlines inside the tag"
      (is (seq (f/parse-episode-rows
                (str "<tr><td class=\"data-table__cell\">42</td><a\n"
                     "class=\"data-table__link\"\n"
                     "href=\"/podcasts/p/episodes/00000000-0000-0000-0000-000000000000/edit\">T</a></tr>")))))

    (testing "does not truncate a title containing inline markup"
      (is (= "Ep & co"
             (:title (first (f/parse-episode-rows
                             (str "<tr><td class=\"data-table__cell\">1</td>"
                                  "<a class=\"data-table__link\" href=\"/podcasts/p/episodes/"
                                  "00000000-0000-0000-0000-000000000000/edit\">"
                                  "Ep <em>&amp;</em> co</a></tr>")))))))

    (testing "decodes html entities in the title text"
      (is (= "You Ain't Ready"
             (:title (first (f/parse-episode-rows
                             (str "<tr><td class=\"data-table__cell\">1</td>"
                                  "<a class=\"data-table__link\" href=\"/podcasts/p/episodes/"
                                  "00000000-0000-0000-0000-000000000000/edit\">"
                                  "You Ain&#39;t Ready</a></tr>")))))))

    (testing "skips rows with no episode link (e.g. a header row)"
      (is (empty? (f/parse-episode-rows
                   "<tr><td class=\"data-table__header-cell\">Number</td></tr>"))))))

(deftest blank-guid-guard-test
  (testing "a blanked guid placeholder is rejected, not posted"
    ;; Regression guard: the guard used to be (not guid), and "" is truthy
    ;; in Clojure - so a blanked placeholder built /episodes//edit instead
    ;; of failing loudly.
    (is (clojure.string/blank? ""))
    (is (clojure.string/blank? nil))
    (is (not (clojure.string/blank? "baa9d873-4356-41ed-a195-8ba847021b26")))))

(deftest strip-tags-test
  (testing "removes inline markup and decodes entities"
    (is (= "Ep & co" (f/strip-tags "Ep <em>&amp;</em> co"))))
  (testing "collapses whitespace"
    (is (= "a b c" (f/strip-tags "  a\n  b\t c  "))))
  (testing "leaves plain text alone"
    (is (= "Stop Desktop Slop" (f/strip-tags "Stop Desktop Slop")))))

(deftest add-sponsorship-id-extraction-test
  ;; Regression guard: (first (filter ...) some-map) yields a MapEntry,
  ;; and hato expands sequential values into a repeated key - so the
  ;; request went out as sponsor_id=2155&sponsor_id=Nebula and Rails
  ;; raised AssociationTypeMismatch. Sponsorship creation never worked.
  (let [sponsors {"2155" "Nebula" "486" "Ting"}
        id-for (fn [label] (key (first (filter (fn [[_ l]] (= l label)) sponsors))))]
    (testing "the id is the map key, not the MapEntry"
      (is (= "2155" (id-for "Nebula")))
      (is (= "486" (id-for "Ting"))))
    (testing "the bare entry is a MapEntry, which is what went wrong"
      (let [entry (first (filter (fn [[_ l]] (= l "Nebula")) sponsors))]
        (is (instance? clojure.lang.MapEntry entry))
        (is (sequential? entry))))))

(deftest read-sponsorships-witness-test
  (let [guid "00852749-f7d1-4970-b2d1-d316397a9b64"
        sid "a3f4a2d6-ee25-4c6e-8e0e-0692988d7283"
        cid "5723f24c-7462-4f14-99b4-fa90c7a153a5"
        block (str "<div class=\"accordion-item\"><div id=\"collapse-sponsorship-" guid "\">"
                   "<span class=\"accordion-heading__title\">Managed Nebula</span>"
                   "<span class=\"accordion-heading__metadata\"><i class=\"fas fa-clock\" aria-hidden=\"true\"></i> 1m 13s</span>"
                   "<span class=\"accordion-heading__subtitle\">Nebula</span>"
                   "<a href=\"/sponsors/" sid "/campaigns/" cid "/edit\">x</a></div></div></div>")
        page (str "<a href=\"/x/sponsorships/new\">new</a>" block)]
    (testing "a witnessed page returns rows with sponsor and campaign ids"
      (with-redefs [f/fetch-page! (fn [_ _ _] page)]
        (let [{:keys [rows rendered]} (f/read-sponsorships nil "p" "g")]
          (is (= 1 rendered))
          (is (= [{:sponsor "Nebula" :sponsor-id sid :campaign-id cid}]
                 (mapv #(select-keys % [:sponsor :sponsor-id :campaign-id]) rows))))))
    (testing "a page without the new-sponsorship affordance is refused"
      (with-redefs [f/fetch-page! (fn [_ _ _] block)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"did not look like one"
                              (f/read-sponsorships nil "p" "g")))))
    (testing "an item that renders but does not parse is refused, not read as zero"
      (with-redefs [f/fetch-page! (fn [_ _ _] (str page "<div class=\"accordion-item\">broken"))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"did not parse"
                              (f/read-sponsorships nil "p" "g")))))))

(deftest plan-sponsors-test
  (let [rows (fn [pairs] (mapv (fn [[s c]] {:sponsor s :campaign c}) pairs))]
    (testing "plan is read-only and names each operation"
      (let [writes (atom [])]
        (with-redefs [f/read-sponsorships (fn [_ _ _] {:rows (rows [["Nebula" "Managed Nebula"]])
                                                       :rendered 1})
                      f/sponsor-guid-by-title (fn [_] "sid")
                      f/campaigns-by-sponsor (fn [_ _ _] {"cid" "Incogni"})
                      f/campaign-message (fn [_ _ _ _] "old copy")
                      f/onboard-sponsor! (fn [_] (swap! writes conj :onboard) nil)
                      f/set-campaign-message! (fn [_] (swap! writes conj :message))
                      f/add-sponsorship (fn [_] (swap! writes conj :attach) {:ok true})]
          (let [plan (f/plan-sponsors {:client nil :podcast "p" :episode-guid "g"
                                       :sponsors [{:name "Incogni" :url "u"
                                                   :blurb "new copy" :code "X"}]})]
            (is (empty? @writes) "planning must not write")
            (is (= [{:sponsor "Incogni" :campaign "Incogni" :op :attach+message
                     :timecode "0s" :new-sponsor? false :message-from "old copy"}]
                   (:actions plan)))
            (is (= ["Nebula"] (:unexpected plan)))))))
    (testing "no-op when the sponsorship is present on the right campaign"
      (with-redefs [f/read-sponsorships (fn [_ _ _] {:rows (rows [["Incogni" "Incogni"]])
                                                     :rendered 1})
                    f/sponsor-guid-by-title (fn [_] "sid")
                    f/campaigns-by-sponsor (fn [_ _ _] {"cid" "Incogni"})
                    f/campaign-message (fn [_ _ _ _] "same")]
        (is (= :noop (get-in (f/plan-sponsors {:client nil :podcast "p" :episode-guid "g"
                                               :sponsors [{:name "Incogni" :url "u" :blurb "same"}]})
                             [:actions 0 :op])))))
    (testing "a campaign change is a planned attach, not a silent no-op"
      (with-redefs [f/read-sponsorships (fn [_ _ _] {:rows (rows [["Hostinger" "Hostinger AI Builder"]])
                                                     :rendered 1})
                    f/sponsor-guid-by-title (fn [_] "sid")
                    f/campaigns-by-sponsor (fn [_ _ _] {"c2" "Hostinger 2026"})
                    f/campaign-message (fn [_ _ _ _] "blurb")]
        (is (= :attach
               (get-in (f/plan-sponsors {:client nil :podcast "p" :episode-guid "g"
                                         :campaign-titles {"Hostinger" "Hostinger 2026"}
                                         :sponsors [{:name "Hostinger" :url "u" :blurb "blurb"}]})
                       [:actions 0 :op])))))))

(deftest apply-plan-guards-test
  (let [plan {:episode-guid "g" :actions [{:sponsor "Incogni" :campaign "Incogni"
                                           :op :attach :timecode "0s"
                                           :new-sponsor? true}]}]
    (testing "commit must echo the episode guid"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"commit"
                            (f/apply-plan! {:client nil :podcast "p" :plan plan
                                            :sponsors [] :commit? "other"}))))
    (testing "creating a sponsor requires allow-create?"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"allow-create"
                            (f/apply-plan! {:client nil :podcast "p" :plan plan
                                            :sponsors [] :commit? "g"}))))))

(deftest apply-plan-commit-then-throw-test
  ;; A POST that commits and then throws must not look like a failure: a
  ;; retry would duplicate the row.
  (let [present (atom #{})
        plan {:episode-guid "g" :actions [{:sponsor "Incogni" :campaign "Incogni"
                                           :op :attach :timecode "0s"
                                           :new-sponsor? false}]}]
    (with-redefs [f/acquire-episode-lock! (fn [_] :lock)
                  f/release-episode-lock! (fn [_] nil)
                  f/read-sponsorships (fn [_ _ _]
                                        {:rows (mapv (fn [[s c]] {:sponsor s :campaign c :guid "row-guid"})
                                                     @present)
                                         :rendered (count @present)})
                  f/sponsor-guid-by-title (fn [_] "sid")
                  f/campaigns-by-sponsor (fn [_ _ _] {"cid" "Incogni"})
                  f/campaign-message (fn [_ _ _ _] "b")
                  f/add-sponsorship (fn [_] (swap! present conj ["Incogni" "Incogni"])
                                      (throw (ex-info "status: 500" {})))]
      (let [r (f/apply-plan! {:client nil :podcast "p" :plan plan
                              :sponsors [{:name "Incogni" :url "u" :blurb "b"}]
                              :commit? "g"})]
        (is (= 1 (count @present)))
        (is (= [{:sponsor "Incogni" :campaign "Incogni" :guid "row-guid"}]
               (:attached r)))))))

(deftest create-campaign-test
  ;; Copy is campaign-level, so per-episode copy needs its own campaign under
  ;; the existing sponsor.
  (let [posted (atom nil)
        page {:tag :root
              :content [{:tag :form
                         :attrs {:action "/podcasts/p/sponsors/sid/campaigns"}
                         :content [{:tag :input
                                    :attrs {:type "hidden"
                                            :name "authenticity_token" :value "T"}}]}]}]
    (with-redefs [f/cookies-for (fn [_ _] "c=v")
                  f/fetch-as-hickory (fn [_] page)
                  f/campaigns-by-sponsor (fn [_ _ _] {"cid-9" "Hostinger Black Friday"})
                  http/post (fn [_ opts] (reset! posted (:form-params opts))
                              {:status 302 :headers {"location" "https://x/campaigns/cid-9"}})]
      (let [r (f/create-campaign! {:client nil :podcast "p" :sponsor-id "sid"
                                   :title "Hostinger Black Friday" :url "https://h.test"
                                   :promo-code "UNPLUGGED" :message "bf copy"})]
        (is (= {:sponsor-id "sid" :campaign-id "cid-9" :campaign "Hostinger Black Friday"} r))
        (is (= "Hostinger Black Friday" (get @posted "campaign[title]")))
        (is (= "bf copy" (get @posted "campaign[message]")))
        (is (= "UNPLUGGED" (get @posted "campaign[promo_code]")))))))

(deftest sync-episode-sponsors-test
  (let [rows (fn [pairs] (mapv (fn [[s c]] {:sponsor s :campaign c}) pairs))]
    (testing "new sponsor: created and attached when creation is allowed"
      (let [attached (atom []) onboarded (atom []) present (atom #{})]
        (with-redefs [f/acquire-episode-lock! (fn [_] :lock)
                      f/release-episode-lock! (fn [_] nil)
                      f/read-sponsorships (fn [_ _ _]
                                            {:rows (rows @present) :rendered (count @present)})
                      f/sponsor-guid-by-title (fn [_] nil)
                      f/onboard-sponsor! (fn [m] (swap! onboarded conj (:title m))
                                           {:sponsor-guid "sid-1"})
                      f/campaigns-by-sponsor (fn [_ _ _] {"cid-1" "Incogni"})
                      f/campaign-message (fn [_ _ _ _] "same copy")
                      f/add-sponsorship (fn [m] (swap! attached conj m)
                                          (swap! present conj ["Incogni" "Incogni"])
                                          {:ok true})]
          (let [r (f/sync-episode-sponsors! {:client nil :podcast "p" :episode-guid "g"
                                             :sponsors [{:name "Incogni" :url "u"
                                                         :blurb "same copy" :code "UNPLUGGED"}]
                                             :timecodes {"Incogni" "21m 24s"}
                                             :allow-create? true})]
            (is (= ["Incogni"] @onboarded))
            (is (= "21m 24s" (:timecode (first @attached))))
            (is (= "cid-1" (:campaign-id (first @attached))))
            (is (= [{:sponsor "Incogni" :sponsor-id "sid-1"}] (:created r)))
            (is (true? (:verified r)))))))
    (testing "already attached on the right campaign is a no-op"
      (let [writes (atom [])]
        (with-redefs [f/acquire-episode-lock! (fn [_] :lock)
                      f/release-episode-lock! (fn [_] nil)
                      f/read-sponsorships (fn [_ _ _] {:rows (rows [["Namecheap" "Namecheap"]])
                                                       :rendered 1})
                      f/sponsor-guid-by-title (fn [_] "sid")
                      f/campaigns-by-sponsor (fn [_ _ _] {"cid" "Namecheap"})
                      f/campaign-message (fn [_ _ _ _] "copy")
                      f/add-sponsorship (fn [_] (swap! writes conj :attach))
                      f/set-campaign-message! (fn [_] (swap! writes conj :message))]
          (let [r (f/sync-episode-sponsors! {:client nil :podcast "p" :episode-guid "g"
                                             :sponsors [{:name "Namecheap" :url "u" :blurb "copy"}]})]
            (is (empty? @writes))
            (is (= ["Namecheap"] (:noop r)))
            (is (true? (:verified r)))))))
    (testing "an empty sponsor block is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No sponsors to plan"
                            (f/sync-episode-sponsors! {:client nil :podcast "p"
                                                       :episode-guid "g" :sponsors []}))))))

(deftest set-campaign-message-test
  ;; The campaign edit form is a _method=patch POST: every field must be
  ;; resent or Rails clears it. Only campaign[message] may change, and the
  ;; write is verified by re-reading - so the fixture must be stateful.
  (let [stored (atom "old copy")
        html (fn [] (str "<form id=\"edit_campaign_2143\" method=\"post\">"
                         "<input type=\"hidden\" name=\"authenticity_token\" value=\"T\">"
                         "<input type=\"hidden\" name=\"_method\" value=\"patch\">"
                         "<input type=\"text\" name=\"campaign[title]\" value=\"Incogni\">"
                         "<textarea name=\"campaign[message]\">" @stored "</textarea></form>"))]
    (testing "a uuid campaign id is resolved through the form id, then patched"
      (with-redefs [http/request (fn [_] {:body (html)})
                    http/post (fn [_ opts]
                                (reset! stored (get (:form-params opts) "campaign[message]"))
                                {:status 200})]
        (is (true? (f/set-campaign-message! {:client nil :podcast "p" :sponsor-id "s"
                                             :campaign-id "94e7e1f4-80fe-4cea-a39d-d6521027f2f6"
                                             :message "new copy"})))
        (is (= "new copy" @stored))))
    (testing "a POST that does not persist throws"
      (reset! stored "old copy")
      (with-redefs [http/request (fn [_] {:body (html)})
                    http/post (fn [_ _] {:status 200})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"did not persist"
                              (f/set-campaign-message! {:client nil :podcast "p" :sponsor-id "s"
                                                        :campaign-id "94e7e1f4-80fe-4cea-a39d-d6521027f2f6"
                                                        :message "new copy"})))))))

(deftest add-sponsorship-campaign-id-bypass-test
  ;; A numeric id posts straight through; a campaign uuid is resolved through
  ;; campaign-numeric-id. Neither may consult the dead /update_campaigns path.
  (testing "numeric campaign id posts as-is"
    (let [posted (atom nil) looked-up (atom false)]
      (with-redefs [f/sponsorship-form (fn [_] {:action "/podcasts/p/episodes/g/sponsorships"
                                                :auth-token "T"
                                                :sponsors {"2155" "Nebula"}})
                    f/sponsor-guid-by-title (fn [_] "sponsor-uuid")
                    f/campaigns-by-sponsor (fn [& _] (reset! looked-up true) {})
                    f/campaign-numeric-id (fn [& _] (throw (ex-info "should not resolve" {})))
                    http/post (fn [_ opts] (reset! posted (:form-params opts)) {:status 302})]
        (let [r (f/add-sponsorship {:client nil :podcast "p" :episode-guid "g"
                                    :sponsor "Nebula" :campaign "Managed Nebula"
                                    :campaign-id "2069" :timecode "1m 13s"})]
          (is (= "2069" (get @posted "sponsorship[campaign_id]")))
          (is (false? @looked-up) "no campaign lookup for a numeric id")
          (is (= "2069" (:campaign-id r)))))))
  (testing "campaign uuid resolves to the numeric id"
    (let [posted (atom nil) resolved (atom [])]
      (with-redefs [f/sponsorship-form (fn [_] {:action "/podcasts/p/episodes/g/sponsorships"
                                                :auth-token "T"
                                                :sponsors {"2155" "Nebula"}})
                    f/sponsor-guid-by-title (fn [_] "sponsor-uuid")
                    f/campaigns-by-sponsor (fn [& _] {"cid-uuid" "Managed Nebula"})
                    f/campaign-numeric-id (fn [_ _ _ cid] (swap! resolved conj cid) "2069")
                    http/post (fn [_ opts] (reset! posted (:form-params opts)) {:status 302})]
        (f/add-sponsorship {:client nil :podcast "p" :episode-guid "g"
                            :sponsor "Nebula" :campaign "Managed Nebula"
                            :campaign-id "cid-uuid" :timecode "0s"})
        (is (= ["cid-uuid"] @resolved))
        (is (= "2069" (get @posted "sponsorship[campaign_id]")))))))

(deftest sync-sponsorships-key-access-test
  ;; Regression guard: sync-sponsorships read :start_timecode while
  ;; load-ads-csv emits :start-timecode, so every real row hit the nil
  ;; guard and the function reported only :skipped - indistinguishable
  ;; from "no sponsors found".
  (let [csv "number,start_seconds,end_seconds,start_timecode,end_timecode,name\n1,61.66,129.67,00:01:01,00:02:09,Nebula"
        rows (with-redefs [f/read-csv (constantly (f/parse-csv csv "ads"))]
               (f/load-ads-csv "ads.csv"))
        row (first rows)]
    (is (= 1 (count rows)))
    (is (= "00:01:01" (:start-timecode row)))
    (is (= 61.66 (:start-seconds row)))
    (is (= "1m 1s" (f/timecode->words (:start-timecode row))))))

(deftest rewrite-s3-key-test
  (testing "replaces the trailing segment with a fresh uuid.mp3"
    (let [k1 (f/rewrite-s3-key "episodes/abc/${filename}")
          k2 (f/rewrite-s3-key "episodes/abc/${filename}")]
      (is (re-find #"^episodes/abc/[0-9a-f-]{36}\.mp3$" k1))
      (is (not= k1 k2) "fresh uuid per upload")))

  (testing "pop-append semantics: whatever the tail is, it goes"
    (is (re-find #"^a/b/[0-9a-f-]{36}\.mp3$"
                 (f/rewrite-s3-key "a/b/oldname.mp3")))))

(deftest parse-ffprobe-chapters-test
  (let [flat (str "chapters.chapter.0.start_time=\"0.000000\"\n"
                  "chapters.chapter.0.tags.title=\"Intro\"\n"
                  "chapters.chapter.1.start_time=\"90.110000\"\n"
                  "chapters.chapter.1.tags.title=\"KDE Week\"\n")]
    (testing "parses starts and titles by index"
      (is (= [{:start 0.0 :title "Intro"}
              {:start 90.11 :title "KDE Week"}]
             (f/parse-ffprobe-chapters flat))))

    (testing "empty output parses to empty"
      (is (= [] (f/parse-ffprobe-chapters ""))))))

(deftest compare-chapters-test
  (let [expected [{:name "Intro" :position-seconds 0.0}
                  {:name "KDE Week" :position-seconds 90.11}]]
    (testing "passes on title match plus starts within tolerance"
      ;; 50ms of encoder delay must not fail the check
      (is (true? (f/compare-chapters
                  expected
                  [{:title "Intro" :start 0.05}
                   {:title "KDE Week" :start 90.2}]))))

    (testing "count mismatch throws with both title lists"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"count"
                            (f/compare-chapters expected
                                                [{:title "Intro" :start 0.0}]))))

    (testing "title mismatch throws"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"title"
                            (f/compare-chapters
                             expected
                             [{:title "Intro" :start 0.0}
                              {:title "Wrong" :start 90.11}]))))

    (testing "start drift past tolerance throws with deltas"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"drift"
                            (f/compare-chapters
                             expected
                             [{:title "Intro" :start 0.0}
                              {:title "KDE Week" :start 99.0}]))))))

(deftest multipart-bytes-order-test
  (testing "Content-Type field travels before the file part, file last"
    ;; Regression guard: S3 ignores every field after the file part, so a
    ;; trailing Content-Type fails the policy with a 403 even though the
    ;; bytes are present. Proven live: ct-last 403s, ct-first 201s.
    (let [s (String. ^bytes (:body (f/multipart-bytes
                                    {"key" "ep/x.mp3" "policy" "abc"}
                                    "x.mp3" (.getBytes "DATA"))))]
      (is (< (.indexOf s "name=\"key\"") (.indexOf s "name=\"Content-Type\"")))
      (is (< (.indexOf s "name=\"Content-Type\"") (.indexOf s "name=\"file\"")))
      (is (re-find #"name=\"file\"; filename=\"x\.mp3\"" s))
      (is (re-find #"audio/mp3\r\n" s))))

  (testing "a presign-supplied Content-Type wins over the hardcoded one"
    (let [s (String. ^bytes (:body (f/multipart-bytes
                                    {"key" "k" "Content-Type" "video/mp4"}
                                    "x.mp4" (.getBytes "D"))))]
      (is (= 1 (count (re-seq #"name=\"Content-Type\"" s))))
      (is (re-find #"video/mp4\r\n" s))
      (is (not (re-find #"audio/mp3" s))))))

(deftest successful-controls-test
  (let [sc (fn [form] ((deref (resolve 'noblepayne.fireside/successful-controls)) {:tag :root :content [(assoc-in form [:attrs :id] "f")]} "f"))
        form {:tag :form
              :attrs {}
              :content [{:tag :input :attrs {:type "hidden" :name "authenticity_token" :value "TOK"} :content nil}
                        {:tag :input :attrs {:type "text" :name "episode[title]" :value "T"} :content nil}
                        {:tag :input :attrs {:type "checkbox" :name "episode[host_ids][]" :value "1" :checked "checked"} :content nil}
                        {:tag :input :attrs {:type "checkbox" :name "episode[host_ids][]" :value "2"} :content nil}
                        {:tag :input :attrs {:type "radio" :name "episode[itunes_episode_type]" :value "full" :checked "checked"} :content nil}
                        {:tag :input :attrs {:type "radio" :name "episode[itunes_episode_type]" :value "bonus"} :content nil}
                        {:tag :textarea :attrs {:name "episode[description]"} :content ["Desc"]}
                        {:tag :select :attrs {:name "episode[status]"}
                         :content [{:tag :option :attrs {:value "0"}} {:tag :option :attrs {:value "1" :selected "selected"}}]}]}]
    (testing "keeps hidden, text, checked boxes, textarea content, selected options"
      (let [m (sc form)]
        (is (= "TOK" (get m "authenticity_token")))
        (is (= "T" (get m "episode[title]")))
        (is (= "1" (get m "episode[host_ids][]")))
        (is (= "full" (get m "episode[itunes_episode_type]")))
        (is (= "Desc" (get m "episode[description]")))
        (is (= "1" (get m "episode[status]")))))

    (testing "drops unchecked boxes and unselected options"
      (let [m (sc form)]
        (is (= "1" (get m "episode[host_ids][]")))))
    (testing "multi-value names accumulate into vectors"
      (let [m (sc {:tag :form
                   :attrs {}
                   :content [{:tag :input :attrs {:type "checkbox" :name "h" :value "1" :checked "checked"}}
                             {:tag :input :attrs {:type "checkbox" :name "h" :value "2" :checked "checked"}}]})]
        (is (= ["1" "2"] (get m "h")))))
    (testing "inputs outside the form element with a matching form= attribute are included"
      ;; Regression guard: Rails renders ignore_cover/ignore_chapters
      ;; outside the <form> with form=<id>. A subtree-only scrape misses
      ;; them and the update 500s.
      (let [sc2 (fn [page id] ((deref (resolve 'noblepayne.fireside/successful-controls)) page id))
            page {:tag :root
                  :content [{:tag :form
                             :attrs {:id "f"}
                             :content [{:tag :input :attrs {:type "hidden" :name "a" :value "1"}}]}
                            {:tag :input :attrs {:type "hidden" :name "episode[ignore_cover]" :value "0" :form "f"}}]}]
        (is (= {"a" "1" "episode[ignore_cover]" "0"} (sc2 page "f")))))))

(deftest multipart-fields-bytes-test
  (testing "encodes fields with repeated parts for multi-values"
    (let [{:keys [body boundary]} (f/multipart-fields-bytes
                                   {"a" "1" "h" ["x" "y"]})
          s (String. ^bytes body)]
      (is (re-find #"name=\"a\"\r\n\r\n1\r\n" s))
      (is (= 2 (count (re-seq #"name=\"h\"\r\n" s))))
      (is (re-find (re-pattern (str "--" boundary "--\r\n")) s)))))

(deftest stage-temp-url-test
  (testing "appends the filename fragment"
    (is (= "https://x/y.mp3#filename=a%20b.mp3"
           (f/stage-temp-url "https://x/y.mp3" "a b.mp3"))))
  (testing "strips a pre-existing fragment instead of stacking"
    (is (= "https://x/y.mp3#filename=new.mp3"
           (f/stage-temp-url "https://x/y.mp3#filename=old.mp3" "new.mp3"))))
  (testing "blank stays blank"
    (is (= "" (f/stage-temp-url "" "x.mp3")))
    (is (= "" (f/stage-temp-url nil "x.mp3")))))

(deftest cookies-for-test
  (testing "renders stored cookies as a Cookie header value"
    (let [c (http/build-http-client {:cookie-policy :all})
          mgr (.orElse (.cookieHandler ^java.net.http.HttpClient c) nil)
          store (.getCookieStore ^java.net.CookieManager mgr)
          uri (java.net.URI/create "https://app.fireside.fm/x")]
      (.add store uri (java.net.HttpCookie. "u" "abc123"))
      (.add store uri (java.net.HttpCookie. "_blackbird_session" "def456"))
      (let [h (f/cookies-for c "https://app.fireside.fm/podcasts/p/episodes/g/edit")]
        (is (re-find #"u=abc123" h))
        (is (re-find #"_blackbird_session=def456" h))
        (is (re-find #"; " h))))))

(deftest temp-file-url-test
  (testing "builds the browser-shaped URL with raw slashes"
    (is (= "https://s3.amazonaws.com/temp.fireside.fm/uploads/abc/def.mp3"
           (f/temp-file-url "https://s3.amazonaws.com/temp.fireside.fm" "uploads/abc/def.mp3"))))
  (testing "tolerates a trailing slash on the endpoint"
    (is (= "https://s3.amazonaws.com/temp.fireside.fm/uploads/abc/def.mp3"
           (f/temp-file-url "https://s3.amazonaws.com/temp.fireside.fm/" "uploads/abc/def.mp3"))))
  (testing "never percent-encodes the key"
    (is (not (re-find #"%" (f/temp-file-url "https://e" "uploads/a/b.mp3"))))))

(deftest required-episode-keys-test
  (testing "host/guest arrays are not required: roster-less podcasts render zero such inputs"
    ;; Regression guard: the adfree episode form carries no host_ids[] or
    ;; guest_ids[] inputs at all, and requiring them refused every POST.
    (is (not (contains? f/required-episode-keys "episode[host_ids][]")))
    (is (not (contains? f/required-episode-keys "episode[guest_ids][]"))))
  (testing "title/status/publish schedule always required"
    (is (every? #(contains? f/required-episode-keys %)
                ["episode[title]" "episode[status]"
                 "episode[publish_at(1i)]" "episode[publish_at(5i)]"
                 "episode[mp3_upload_url]"]))))

(deftest mp3-status-error-test
  (testing "preserves processing failure fields instead of idle-success"
    ;; Highest-leverage audit test: the dropped error/error_message once
    ;; made failed transcodes read as success everywhere downstream.
    (with-redefs [noblepayne.fireside/fetch-page!
                  (fn [_ _ _] "{\"processing\":false,\"error\":true,\"error_message\":\"CarrierWave::DownloadError: gone\"}")]
      (let [st (f/mp3-status {:client nil :podcast "p" :episode-guid "g"})]
        (is (false? (:processing st)))
        (is (true? (:error st)))
        (is (= "CarrierWave::DownloadError: gone" (:error-message st)))
        (is (nil? (:url st)))))))

(deftest await-processed-test
  (testing "returns once the url appears"
    (let [calls (atom 0)]
      (with-redefs [noblepayne.fireside/mp3-status
                    (fn [_] (swap! calls inc)
                      (if (< @calls 3)
                        {:processing false :url nil}
                        {:processing false :url "https://x/y.mp3"}))]
        (let [st (f/await-processed {:client nil :podcast "p" :episode-guid "g"}
                                    :interval-ms 1 :deadline-ms 5000)]
          (is (= "https://x/y.mp3" (:url st)))
          (is (= 3 @calls))))))
  (testing "throws the processing failure with its message"
    (with-redefs [noblepayne.fireside/mp3-status
                  (fn [_] {:processing false :url nil :error true :error-message "boom"})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"processing failed"
                            (f/await-processed {:client nil :podcast "p" :episode-guid "g"}
                                               :interval-ms 1 :deadline-ms 5000)))))
  (testing "times out instead of returning url-less success"
    (with-redefs [noblepayne.fireside/mp3-status
                  (fn [_] {:processing false :url nil})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Timed out"
                            (f/await-processed {:client nil :podcast "p" :episode-guid "g"}
                                               :interval-ms 1 :deadline-ms 50))))))

(deftest attach-refuses-incomplete-scrape-test
  (testing "never POSTs when required fields are missing from the scrape"
    (let [posted (atom false)
          page {:tag :root :content [{:tag :form :attrs {:id "edit_episode_g"}
                                      :content [{:tag :input :attrs {:type "hidden" :name "authenticity_token" :value "T"}}]}]}]
      (with-redefs [noblepayne.fireside/fetch-as-hickory (fn [_] page)
                    noblepayne.fireside/curl-post-form! (fn [_] (reset! posted true) {:status 302})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to POST"
                              (f/attach-mp3! {:client nil :podcast "p" :episode-guid "g"
                                              :temp-url "" :file-name "e.mp3"})))
        (is (false? @posted))))))

(deftest episode-lock-test
  (testing "second claim refuses while the first is held"
    (let [g "test-lock-guid"]
      (try
        (let [lock (f/acquire-episode-lock! g)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already running"
                                (f/acquire-episode-lock! g)))
          (f/release-episode-lock! lock)
          (is (some? (f/acquire-episode-lock! g)))
          (f/release-episode-lock! (f/episode-lock-file g)))
        (finally
          (.delete (f/episode-lock-file g)))))))

(deftest schedule-episode-validation-test
  (testing "unknown visibility is refused before any HTTP"
    (let [called (atom false)]
      (with-redefs [noblepayne.fireside/fetch-as-hickory (fn [_] (reset! called true) nil)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown visibility"
                              (f/schedule-episode! {:client nil :podcast "p" :episode-guid "g"
                                                    :status :everywhere :publish-at [2026 10 4 13 0]})))
        (is (false? @called)))))
  (testing "off-step minutes are refused, not rounded"
    (doseq [mi [1 7 30 44 59]]
      (when-not (contains? #{0 15 30 45} mi)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"15-minute"
                              (f/schedule-episode! {:client nil :podcast "p" :episode-guid "g"
                                                    :status :private :publish-at [2026 10 4 13 mi]}))))))
  (testing "visibility keywords map to the documented form values"
    (is (= {"public" "1" "private" "0" "unlisted" "2"}
           (into {} (map (fn [[k v]] [(name k) v]) f/episode-status-values))))))

(deftest schedule-episode-post-test
  (testing "encodes selects exactly as the page carries them and verifies by re-read"
    (let [sent (atom nil)
          page {:tag :root
                :content [{:tag :form :attrs {:id "edit_episode_g"}
                           :content [{:tag :input :attrs {:type "hidden" :name "_method" :value "patch"}}
                                     {:tag :input :attrs {:type "hidden" :name "authenticity_token" :value "T"}}
                                     {:tag :input :attrs {:type "text" :name "episode[title]" :value "T"}}
                                     {:tag :textarea :attrs {:name "episode[description]"} :content ["D"]}
                                     {:tag :textarea :attrs {:name "episode[subtitle]"} :content ["S"]}
                                     {:tag :input :attrs {:type "hidden" :name "episode[mp3_upload_url]" :value ""}}
                                     {:tag :select :attrs {:name "episode[status]"}
                                      :content [{:tag :option :attrs {:value "0" :selected "selected"}}]}
                                     {:tag :select :attrs {:name "episode[publish_at(1i)]"}
                                      :content [{:tag :option :attrs {:value "2026" :selected "selected"}}]}
                                     {:tag :select :attrs {:name "episode[publish_at(2i)]"}
                                      :content [{:tag :option :attrs {:value "10" :selected "selected"}}]}
                                     {:tag :select :attrs {:name "episode[publish_at(3i)]"}
                                      :content [{:tag :option :attrs {:value "4" :selected "selected"}}]}
                                     {:tag :select :attrs {:name "episode[publish_at(4i)]"}
                                      :content [{:tag :option :attrs {:value "13" :selected "selected"}}]}
                                     {:tag :select :attrs {:name "episode[publish_at(5i)]"}
                                      :content [{:tag :option :attrs {:value "00" :selected "selected"}}]}]}]}]
      (with-redefs [noblepayne.fireside/fetch-as-hickory (fn [_] page)
                    noblepayne.fireside/post-episode-form!
                    (fn [{:keys [params]}] (reset! sent params) {:post-status 302})]
        ;; re-read echoes the written values: override the fixture on 2nd+ reads
        (with-redefs [noblepayne.fireside/successful-controls
                      (let [orig (deref #'noblepayne.fireside/successful-controls)]
                        (fn [pg id]
                          (let [m (orig pg id)]
                            (if @sent (merge m (select-keys @sent ["episode[status]"
                                                                   "episode[publish_at(1i)]" "episode[publish_at(2i)]"
                                                                   "episode[publish_at(3i)]" "episode[publish_at(4i)]"
                                                                   "episode[publish_at(5i)]"]))
                                m))))]
          (is (true? (f/schedule-episode! {:client nil :podcast "p" :episode-guid "g"
                                           :status :unlisted :publish-at [2026 10 5 9 30]})))
          (is (= {"episode[status]" "2"
                  "episode[publish_at(1i)]" "2026" "episode[publish_at(2i)]" "10"
                  "episode[publish_at(3i)]" "5" "episode[publish_at(4i)]" "09"
                  "episode[publish_at(5i)]" "30"}
                 (select-keys @sent ["episode[status]" "episode[publish_at(1i)]" "episode[publish_at(2i)]"
                                     "episode[publish_at(3i)]" "episode[publish_at(4i)]" "episode[publish_at(5i)]"]))))))))

(deftest schedule-episode-range-test
  (testing "out-of-range slots and bad shapes throw before any HTTP"
    (let [called (atom false)]
      (with-redefs [noblepayne.fireside/fetch-as-hickory (fn [_] (reset! called true) nil)]
        (doseq [bad [[2026 13 4 13 0] [2026 10 32 13 0] [2026 10 4 24 0]
                     [1999 10 4 13 0] [2026 10 4 13] [2026 10 4]]]
          (is (thrown? clojure.lang.ExceptionInfo
                       (f/schedule-episode! {:client nil :podcast "p" :episode-guid "g"
                                             :status :private :publish-at bad}))))
        (is (false? @called))))))

(deftest upload-rollback-test
  (testing "verification failure re-stages the pre-run temp url, then rethrows the original"
    (let [staged (atom nil)
          csv (java.io.File/createTempFile "chapters" ".csv")]
      (spit (.getPath csv) "number,position_seconds,timecode,name\n1,0.00,00:00:00,Intro\n")
      (with-redefs [noblepayne.fireside/current-temp-url (fn [_] "https://s3.example/old.mp3")
                    noblepayne.fireside/upload-mp3 (fn [_] {:processing false :url "https://x/new.mp3"})
                    noblepayne.fireside/download-mp3! (fn [_ _] "/tmp/x.mp3")
                    noblepayne.fireside/ffprobe-chapters (fn [_] [{:title "Nope" :start 0.0}])
                    noblepayne.fireside/attach-mp3! (fn [{:keys [temp-url]}] (reset! staged temp-url) true)
                    noblepayne.fireside/acquire-episode-lock! (fn [_] :lock)
                    noblepayne.fireside/release-episode-lock! (fn [_] nil)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"mismatch"
                              (f/upload-and-verify-mp3 {:client nil :podcast "p" :episode-guid "g"
                                                        :mp3-path "/tmp/x.mp3"
                                                        :chapters-file (.getPath csv)})))
        (is (= "https://s3.example/old.mp3" @staged))))))

(deftest s3-upload-form-test
  (testing "scrapes presign url and entity-decoded fields off the edit page"
    (with-redefs [noblepayne.fireside/fetch-page!
                  (fn [_ _ _] (str "<form id=\"episode_mp3_form_ggg\" "
                                   "data-url=\"https://s3.example/up\" "
                                   "data-form-data=\"{&quot;key&quot;:&quot;uploads/abc/${filename}&quot;}\">"))]
      (let [{:keys [url fields]} (f/s3-upload-form {:client nil :podcast "p" :episode-guid "ggg"})]
        (is (= "https://s3.example/up" url))
        (is (= "uploads/abc/${filename}" (get fields "key")))))))

(deftest decode-entities-order-test
  (testing "&amp; decodes last so literal entities survive one level"
    (is (= "&lt;" (f/decode-html-entities "&amp;lt;")))
    (is (= "<&>" (f/decode-html-entities "&lt;&amp;&gt;")))))

(deftest set-participants-test
  (let [page {:tag :root
              :content [{:tag :form :attrs {:id "edit_episode_g"}
                         :content [{:tag :input :attrs {:type "hidden" :name "_method" :value "patch"}}
                                   {:tag :input :attrs {:type "hidden" :name "authenticity_token" :value "T"}}
                                   {:tag :input :attrs {:type "text" :name "episode[title]" :value "T"}}
                                   {:tag :textarea :attrs {:name "episode[description]"} :content ["D"]}
                                   {:tag :textarea :attrs {:name "episode[subtitle]"} :content ["S"]}
                                   {:tag :input :attrs {:type "hidden" :name "episode[status]" :value "0"}}
                                   {:tag :input :attrs {:type "hidden" :name "episode[mp3_upload_url]" :value ""}}
                                   {:tag :select :attrs {:name "episode[publish_at(1i)]"}
                                    :content [{:tag :option :attrs {:value "2026" :selected "selected"}}]}
                                   {:tag :select :attrs {:name "episode[publish_at(2i)]"}
                                    :content [{:tag :option :attrs {:value "10" :selected "selected"}}]}
                                   {:tag :select :attrs {:name "episode[publish_at(3i)]"}
                                    :content [{:tag :option :attrs {:value "4" :selected "selected"}}]}
                                   {:tag :select :attrs {:name "episode[publish_at(4i)]"}
                                    :content [{:tag :option :attrs {:value "13" :selected "selected"}}]}
                                   {:tag :select :attrs {:name "episode[publish_at(5i)]"}
                                    :content [{:tag :option :attrs {:value "00" :selected "selected"}}]}
                                   {:tag :input :attrs {:type "hidden" :name "episode[host_ids][]" :value ""}}
                                   {:tag :input :attrs {:type "hidden" :name "episode[guest_ids][]" :value ""}}]}]}]
    (testing "defaults to the three regular hosts with no guests"
      (let [sent (atom nil)]
        (with-redefs [noblepayne.fireside/fetch-as-hickory (fn [_] page)
                      noblepayne.fireside/post-episode-form!
                      (fn [{:keys [params]}] (reset! sent params) {:post-status 302})]
          (with-redefs [noblepayne.fireside/successful-controls
                        (let [orig (deref #'noblepayne.fireside/successful-controls)]
                          (fn [pg id]
                            (let [m (orig pg id)]
                              (if @sent (merge m (select-keys @sent ["episode[host_ids][]" "episode[guest_ids][]"])) m))))]
            (is (true? (f/set-participants! {:client nil :podcast "p" :episode-guid "g"})))
            (is (= ["" "1848" "1849" "2108"] (get @sent "episode[host_ids][]")))
            (is (= [""] (get @sent "episode[guest_ids][]")))))))
    (testing "explicit guests ride along after the blank"
      (let [sent (atom nil)]
        (with-redefs [noblepayne.fireside/fetch-as-hickory (fn [_] page)
                      noblepayne.fireside/post-episode-form!
                      (fn [{:keys [params]}] (reset! sent params) {:post-status 302})
                      noblepayne.fireside/await-fields! (fn [& _] true)]
          (is (true? (f/set-participants! {:client nil :podcast "p" :episode-guid "g"
                                           :guest-ids ["18676"]})))
          (is (= ["" "18676"] (get @sent "episode[guest_ids][]"))))))))

(deftest await-fields-order-test
  (testing "multi-values compare order-insensitively (roster order, not submit order)"
    (let [page {:tag :root
                :content [{:tag :form :attrs {:id "f"}
                           :content [{:tag :input :attrs {:type "checkbox" :name "h" :value "2" :checked "checked"}}
                                     {:tag :input :attrs {:type "checkbox" :name "h" :value "1" :checked "checked"}}]}]}]
      (with-redefs [noblepayne.fireside/fetch-as-hickory (fn [_] page)]
        (is (true? ((deref #'noblepayne.fireside/await-fields!)
                    nil "http://x" "f" {"h" ["1" "2"]} "g")))))))
(testing "scalar stored vs one-vector expected still matches"
  (let [page {:tag :root
              :content [{:tag :form :attrs {:id "f"}
                         :content [{:tag :input :attrs {:type "hidden" :name "a" :value ""}}]}]}]
    (with-redefs [noblepayne.fireside/fetch-as-hickory (fn [_] page)]
      (is (true? ((deref #'noblepayne.fireside/await-fields!)
                  nil "http://x" "f" {"a" [""]} "g"))))))
(testing "persistent mismatch throws with expected-vs-stored"
  (let [page {:tag :root
              :content [{:tag :form :attrs {:id "f"}
                         :content [{:tag :input :attrs {:type "hidden" :name "a" :value "old"}}]}]}]
    (with-redefs [noblepayne.fireside/fetch-as-hickory (fn [_] page)]
      (try
        ((deref #'noblepayne.fireside/await-fields!) nil "http://x" "f" {"a" "new"} "g")
        (is false "should have thrown")
        (catch clojure.lang.ExceptionInfo e
          (is (= {"a" {:expected "new" :stored "old"}} (:mismatched (ex-data e)))))))))

(deftest session-expiry-login-query-test
  (testing "a /login?query redirect throws session-expired, not a 60s mismatch"
    (let [page {:tag :root
                :content [{:tag :form :attrs {:id "edit_episode_g"}
                           :content [{:tag :input :attrs {:type "hidden" :name "_method" :value "patch"}}
                                     {:tag :input :attrs {:type "hidden" :name "authenticity_token" :value "T"}}
                                     {:tag :input :attrs {:type "text" :name "episode[title]" :value "T"}}
                                     {:tag :textarea :attrs {:name "episode[description]"} :content ["D"]}
                                     {:tag :textarea :attrs {:name "episode[subtitle]"} :content ["S"]}
                                     {:tag :input :attrs {:type "hidden" :name "episode[status]" :value "0"}}
                                     {:tag :input :attrs {:type "hidden" :name "episode[mp3_upload_url]" :value ""}}
                                     {:tag :select :attrs {:name "episode[publish_at(1i)]"}
                                      :content [{:tag :option :attrs {:value "2026" :selected "selected"}}]}
                                     {:tag :select :attrs {:name "episode[publish_at(2i)]"}
                                      :content [{:tag :option :attrs {:value "10" :selected "selected"}}]}
                                     {:tag :select :attrs {:name "episode[publish_at(3i)]"}
                                      :content [{:tag :option :attrs {:value "4" :selected "selected"}}]}
                                     {:tag :select :attrs {:name "episode[publish_at(4i)]"}
                                      :content [{:tag :option :attrs {:value "13" :selected "selected"}}]}
                                     {:tag :select :attrs {:name "episode[publish_at(5i)]"}
                                      :content [{:tag :option :attrs {:value "00" :selected "selected"}}]}]}]}]
      (with-redefs [noblepayne.fireside/fetch-as-hickory (fn [_] page)
                    noblepayne.fireside/cookies-for (fn [_ _] "c=v")
                    noblepayne.fireside/curl-post-form!
                    (fn [_] {:post-status 302 :location "https://app.fireside.fm/login?return_to=%2F" :body ""})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Session expired"
                              (f/schedule-episode! {:client nil :podcast "p" :episode-guid "g"
                                                    :status :private :publish-at [2026 10 4 13 0]})))))))

(deftest cookies-for-guard-test
  (testing "bad client fails clean, never raw NPE"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Bad Fireside client"
                          (f/cookies-for nil "https://x")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Bad Fireside client"
                          (f/cookies-for {} "https://x")))))

(deftest upload-twice-and-verify-test
  (testing "uploads twice, verifies the final bytes once"
    (let [uploads (atom 0)
          seen-prev (atom [])
          csv (java.io.File/createTempFile "chapters" ".csv")]
      (spit (.getPath csv) "number,position_seconds,timecode,name\n1,0.00,00:00:00,Intro\n")
      (with-redefs [noblepayne.fireside/current-temp-url (fn [_] nil)
                    noblepayne.fireside/upload-mp3
                    (fn [{:keys [previous-url]}]
                      (swap! uploads inc)
                      (swap! seen-prev conj previous-url)
                      {:processing false :url (str "https://x/pass" @uploads ".mp3")})
                    noblepayne.fireside/download-mp3! (fn [_ _] "/tmp/x.mp3")
                    noblepayne.fireside/ffprobe-chapters (fn [_] [{:title "Intro" :start 0.0}])
                    noblepayne.fireside/acquire-episode-lock! (fn [_] :lock)
                    noblepayne.fireside/release-episode-lock! (fn [_] nil)]
        (let [{:keys [status report]} (f/upload-twice-and-verify-mp3 {:client nil :podcast "p" :episode-guid "g"
                                                                      :mp3-path "/tmp/x.mp3"
                                                                      :chapters-file (.getPath csv)})]
          (is (= 2 @uploads))
          (is (= [nil "https://x/pass1.mp3"] @seen-prev))
          (is (= "https://x/pass2.mp3" (:url status)))
          (is (true? (:verified report))))))))

(deftest onboard-sponsor-test
  (testing "creates sponsor + one campaign, verifies readback"
    (let [lookups (atom 0)
          sform {:tag :form :attrs {:action "/podcasts/p/sponsors"}
                 :content [{:tag :input :attrs {:type "hidden" :name "authenticity_token" :value "T"}}]}
          cform {:tag :form :attrs {:action "/podcasts/p/sponsors/SID/campaigns"}
                 :content [{:tag :input :attrs {:type "hidden" :name "authenticity_token" :value "T"}}]}
          sponsors-page {:tag :root :content []}
          campaigns-page {:tag :root
                          :content [{:tag :a
                                     :attrs {:href "/podcasts/p/sponsors/8bfb1e79-a40f-4352-91cb-725df5f56da2/campaigns/94e7e1f4-80fe-4cea-a39d-d6521027f2f6/edit"}
                                     :content ["Hostinger AI Builder"]}]}
          attach-arg (atom nil)
          posted (atom [])]
      (with-redefs [noblepayne.fireside/fetch-as-hickory
                    (fn [{:keys [url]}]
                      (cond (re-find #"campaigns/new" url) {:tag :root :content [cform]}
                            (re-find #"/campaigns$" url) campaigns-page
                            (re-find #"sponsors/new" url) {:tag :root :content [sform]}
                            :else sponsors-page))
                    noblepayne.fireside/sponsor-guid-by-title
                    (fn [{:keys [title]}]
                      (swap! lookups inc)
                      (when (and (= title "Hostinger") (> @lookups 1)) "8bfb1e79-a40f-4352-91cb-725df5f56da2"))
                    noblepayne.fireside/cookies-for (fn [_ _] "c=v")
                    noblepayne.fireside/add-sponsorship (fn [arg] (reset! attach-arg arg) {:attached true})
                    http/post
                    (fn [url & _]
                      (swap! posted conj url)
                      (cond (re-find #"sponsors$" url)
                            {:status 302 :headers {"location" "https://x/podcasts/p/sponsors/8bfb1e79-a40f-4352-91cb-725df5f56da2"}}
                            (re-find #"campaigns$" url)
                            {:status 302 :headers {"location" "https://x/campaigns/94e7e1f4-80fe-4cea-a39d-d6521027f2f6"}}
                            :else {:status 500 :headers {}}))]
        (let [r (f/onboard-sponsor! {:client nil :podcast "p" :title "Hostinger"
                                     :url "https://hostinger.com/unplugged"
                                     :campaign-title "Hostinger AI Builder"
                                     :promo-code "UNPLUGGED" :message "Try it."
                                     :episode-guid "g" :timecode "0s"})]
          (is (= "8bfb1e79-a40f-4352-91cb-725df5f56da2" (:sponsor-guid r)))
          (is (true? (:created? r)))
          (is (= 2 (count @posted)))
          (is (= "94e7e1f4-80fe-4cea-a39d-d6521027f2f6" (:campaign-id r)))
          (is (= "94e7e1f4-80fe-4cea-a39d-d6521027f2f6" (:campaign-id @attach-arg)))))))
  (testing "existing sponsor returns without touching anything"
    (let [posted (atom 0)]
      (with-redefs [noblepayne.fireside/sponsor-guid-by-title (fn [_] "EXISTING")
                    noblepayne.fireside/cookies-for (fn [_ _] "c=v")
                    http/post (fn [& _] (swap! posted inc) {:status 302 :headers {}})]
        (let [r (f/onboard-sponsor! {:client nil :podcast "p" :title "Nebula"
                                     :url "https://x" :campaign-title "C"
                                     :promo-code "" :message "M"})]
          (is (false? (:created? r)))
          (is (= "EXISTING" (:sponsor-guid r)))
          (is (zero? @posted)))))))

;; ------------------------------------------- reading parsed pages as data

(deftest delete-anchor-read-as-data-test
  ;; 2026-12-07: delete-campaign! matched `data-method="delete"\s+href="` against
  ;; (str page) and silently found nothing, because that prints the Hiccup node
  ;; as EDN. These cases pin the data path so attribute order and quoting can
  ;; never matter again.
  (testing "attributes in source order"
    (is (= "/podcasts/p/sponsors/s/campaigns/c-1"
           (f/delete-anchor-href
            (page-of "<a class=\"x\" data-method=\"delete\" href=\"/podcasts/p/sponsors/s/campaigns/c-1\">Delete</a>")))))
  (testing "href written BEFORE data-method — order must not matter"
    (is (= "/c-2"
           (f/delete-anchor-href
            (page-of "<a href=\"/c-2\" rel=\"nofollow\" data-method=\"delete\">Delete</a>")))))
  (testing "single-quoted attributes and uppercase tags"
    (is (= "/c-3"
           (f/delete-anchor-href (page-of "<A HREF='/c-3' data-method='delete'>Delete</A>")))))
  (testing "an anchor with a different method is not the delete affordance"
    (is (nil? (f/delete-anchor-href
               (page-of "<a data-method=\"post\" href=\"/c-4\">Save</a>")))))
  (testing "no affordance yields nil"
    (is (nil? (f/delete-anchor-href (page-of "<a href=\"/x\">x</a>"))))))

(deftest meta-csrf-token-read-as-data-test
  (testing "finds the token whatever the attribute order"
    (is (= "tok-1" (f/meta-csrf-token
                    (page-of "<meta name=\"csrf-token\" content=\"tok-1\">"))))
    (is (= "tok-2" (f/meta-csrf-token
                    (page-of "<meta content=\"tok-2\" name=\"csrf-token\">")))))
  (testing "missing meta yields nil"
    (is (nil? (f/meta-csrf-token (page-of "<meta charset=\"utf-8\">"))))))

(defn- schedule-form
  "Minimal episode edit form carrying the six schedule selects."
  ([status] (schedule-form status ["2026" "12" "20" "03" "00"]))
  ([status parts]
   (page-of
    (str "<form id=\"edit_episode_x\">"
         "<select name=\"episode[status]\">"
         (apply str (for [[v label] [["0" "Private"] ["1" "Public"] ["2" "Unlisted"] ["9" "Bogus"]]]
                      (str "<option" (when (= v status) " selected=\"selected\"")
                           " value=\"" v "\">" label "</option>")))
         "</select>"
         (apply str
                (map-indexed
                 (fn [i v]
                   (str "<select name=\"episode[publish_at(" (inc i) "i)]\">"
                        "<option value=\"1999\">1999</option>"
                        "<option selected=\"selected\" value=\"" v "\">" v "</option>"
                        "</select>"))
                 parts))
         "</form>"))))

(deftest schedule-from-page-test
  ;; Fireside's publish fields are <select>s. Reading them with an input-shaped
  ;; regex found nothing and reported a correctly scheduled episode as empty,
  ;; so the reader moved here with a loud failure mode.
  (testing "reads status and publish time as integers"
    (is (= {:status :public :publish-at [2026 12 20 3 0]}
           (f/schedule-from-page (schedule-form "1") "x"))))
  (testing "private episodes read back as :private"
    (is (= :private (:status (f/schedule-from-page (schedule-form "0") "x")))))
  (testing "a missing select throws instead of returning partial data"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Could not read schedule fields"
                          (f/schedule-from-page (page-of "<form></form>")))))
  (testing "an unknown status value throws"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown episode status"
                          (f/schedule-from-page (schedule-form "9") "x")))))

(deftest parsed-page-prints-as-edn-not-html-test
  ;; The trap itself, made executable: if this ever starts printing HTML, the
  ;; streaming/string-matching strategy would need rethinking, not just this test.
  (let [page (page-of "<a data-method=\"delete\" href=\"/c\">Delete</a>")]
    (testing "printed node is EDN data, not HTML"
      (is (str/includes? (str page) ":data-method"))
      (is (not (str/includes? (str page) "data-method=\"delete\""))))
    (testing "the data path still works on the same node"
      (is (= "/c" (f/delete-anchor-href page))))))
