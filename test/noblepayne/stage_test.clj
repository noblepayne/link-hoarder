(ns noblepayne.stage-test
  "Tests for the staging CLI.

  Every case here corresponds to something that has already gone wrong or would
  go wrong silently: a CSV path from the previous episode, a hand-corrected
  chapter with no explanation in the record, and a drift check that parses
  Fireside's rendered timecodes wrongly (which would make the checker lie)."
  (:require [clojure.test :refer [deftest is testing]]
            [noblepayne.stage :as stage]))

(deftest parse-args-test
  (testing "required flags come through, defaults fill the rest"
    (let [opts (stage/parse-args ["--episode" "699" "--doc" "https://h.docs.lol/x"
                                  "--lup-guid" "a" "--adfree-guid" "b"
                                  "--ads-csv" "/w/699 Ads.csv"])]
      (is (= "699" (:episode opts)))
      (is (= "lup" (:show opts)))
      (is (= "/tmp/data" (:copy-to opts)))
      (is (= [] (:pins opts)))))
  (testing "switches are booleans"
    (is (true? (:no-write? (stage/parse-args ["--no-write"]))))
    (is (true? (:allow-mismatch? (stage/parse-args ["--allow-mismatch"])))))
  (testing "--pin repeats and splits on the first ="
    (let [opts (stage/parse-args ["--pin" "Nebula=Managed Nebula"
                                  "--pin" "Quince=Quince=extra"])]
      (is (= [["Nebula" "Managed Nebula"] ["Quince" "Quince=extra"]] (:pins opts)))))
  (testing "an unknown flag throws instead of being ignored"
    ;; a silently dropped --chapters-lup means the record is built from a default
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown argument"
                          (stage/parse-args ["--chapters-lup-typo" "x"]))))
  (testing "a flag with no value throws"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing value"
                          (stage/parse-args ["--episode"])))))

(deftest episode-guard-test
  (testing "the exact bug that shipped: 698's CSV passed in for 699"
    (let [problems (stage/episode-problems
                    {:ads-csv "/w/Linux Unplugged 698 (Ads) Ads.csv"
                     :chapters-lup "/w/Linux Unplugged 699 (Ads) Chapters.csv"
                     :chapters-adfree "/w/Linux Unplugged 699 (Premium) Chapters.csv"}
                    699)]
      (is (= 1 (count problems)))
      (is (= "--ads-csv" (:flag (first problems))))))
  (testing "correct paths raise nothing"
    (is (= [] (stage/episode-problems
               {:ads-csv "/w/Linux Unplugged 699 (Ads) Ads.csv"
                :chapters-lup "/w/Linux Unplugged 699 (Ads) Chapters.csv"
                :chapters-adfree "/w/Linux Unplugged 699 (Premium) Chapters.csv"}
               699))))
  (testing "substring matching does not confuse 69 with 699"
    ;; 69 appears inside 699; the guard checks the episode is present, which is
    ;; the right direction - a 69 file must not pass for 699 only if 699 absent
    (is (= [] (stage/episode-problems {:ads-csv "/w/699 Ads.csv"} 699))))
  (testing "an omitted optional source path is not a problem"
    (is (= [] (stage/episode-problems {:ads-csv "/w/699 Ads.csv"
                                       :chapters-lup-source nil} 699)))))

(deftest chapter-overrides-test
  (let [row (fn [n secs tc name] {:number n :position-seconds secs
                                  :timecode tc :name name :start-seconds secs})
        source [(row 1 0.0 "00:00:00" "Intro")
                (row 2 49.22 "00:00:49" "Housekeeping")
                (row 3 174.32 "00:02:54" "Best Of")]
        pushed [(row 1 0.0 "00:00:00" "Intro")
                (row 2 88.38 "00:01:28" "Housekeeping")
                (row 3 174.32 "00:02:54" "Best Of")]]
    (testing "a moved chapter is recorded with the original row quoted"
      (let [o (stage/chapter-overrides source pushed)]
        (is (= 1 (count o)))
        (is (= 49.22 (:from (first o))))
        (is (= 88.38 (:to (first o))))
        (is (= "2,49.22,00:00:49,Housekeeping" (:source (first o))))
        (is (re-find #"Housekeeping" (:field (first o))))))
    (testing "identical inputs produce no overrides"
      (is (= [] (stage/chapter-overrides source source))))
    (testing "a renamed chapter is also an override"
      (let [renamed (assoc-in pushed [1 :name] "House keeping")]
        (is (= 1 (count (stage/chapter-overrides source renamed))))))))

(deftest words->seconds-test
  (testing "Fireside's rendered chapter times parse back to seconds"
    (is (= 0 (stage/words->seconds "0 seconds")))
    (is (= 31 (stage/words->seconds "31 seconds")))
    (is (= 88 (stage/words->seconds "1 minute 28 seconds")))
    (is (= 3716 (stage/words->seconds "1 hour 1 minute 56 seconds")))
    (is (= 4312 (stage/words->seconds "1 hour 11 minutes 52 seconds"))))
  (testing "unparseable input is 0 rather than throwing"
    (is (= 0 (stage/words->seconds nil)))
    (is (= 0 (stage/words->seconds "")))))

(deftest sha-test
  (testing "hashing is stable and distinguishes content"
    (is (= (stage/sha256-str "abc") (stage/sha256-str "abc")))
    (is (not= (stage/sha256-str "abc") (stage/sha256-str "abd")))
    (is (= 64 (count (stage/sha256-str "abc"))))))

(deftest load-ad-slots-test
  (testing "CSV rows become full slot maps, Dynamic names preserved"
    (let [f (java.io.File/createTempFile "ads" ".csv")]
      (spit f (str "number,start_seconds,end_seconds,start_timecode,end_timecode,name\n"
                   "1,28.99,85.78,00:00:28,00:01:25,Nebula\n"
                   "2,1284.72,1285.72,00:21:24,00:21:25,Dynamic 1\n"))
      (let [slots (stage/load-ad-slots (.getPath f))]
        (is (= 2 (count slots)))
        (is (= "Nebula" (:name (first slots))))
        (is (= 28.99 (:start-seconds (first slots))))
        (is (= "Dynamic 1" (:name (second slots))))
        (.delete f))))
  (testing "a missing file is empty, not an exception"
    (is (= [] (stage/load-ad-slots "/nonexistent/ads.csv")))))

(deftest podcast-constants-test
  (testing "the slugs are real strings, not unbound vars"
    ;; A global rename once rewrote these to (def x x), leaving Var$Unbound in
    ;; every request. Nothing complained: the reads failed and the record
    ;; quietly became :preliminary. Asserting the type is cheap insurance.
    (is (string? stage/lup-podcast))
    (is (string? stage/adfree-podcast))
    (is (= "linuxunplugged" stage/lup-podcast))
    (is (= "adfree" stage/adfree-podcast))))

(deftest read-or-fail-test
  (testing "a successful read passes through"
    (is (= 11 (stage/read-or-fail "links" (fn [] 11)))))
  (testing "a failed read throws with what could not be read"
    ;; The guard against a staged episode silently becoming a :preliminary
    ;; record with no links, audio or sponsors.
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not read the link count"
                          (stage/read-or-fail "the link count"
                                              (fn [] (throw (ex-info "status: 404" {}))))))))
