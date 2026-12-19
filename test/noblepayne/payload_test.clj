(ns noblepayne.payload-test
  "Tests for the /tmp/data payload contract.

  The point of these: every check here is one that has lied before. An empty
  chapter list reported `:chapters :ok`; a four-tag house tail reported
  `:tags :ok`; a stale index reported `no change`. Each test names the failure
  it is meant to catch, and the fault was seeded by hand to confirm it bites."
  (:require [clojure.test :refer [deftest is testing]]
            [noblepayne.payload :as p]))

(def ^:private good-chapters
  {:lup [{:name "Intro" :start-seconds 0.0} {:name "Outro" :start-seconds 100.0}]
   :adfree [{:name "Intro" :start-seconds 0.0} {:name "Outro" :start-seconds 90.0}]})

(def ^:private good-inputs
  {:episode 698
   :show "LUP"
   :doc "https://h.docs.lol/example"
   :lup-guid "guid-lup"
   :adfree-guid "guid-adfree"
   :title "A Title"
   :description "A description that is long enough."
   :tags ["one" "two" "three" "four" "five"]
   :links [{:title "L" :href "https://x.test"}]
   :links-members [{:title "M" :href "https://y.test"}]
   :ad-slots [{:number 1 :name "Nebula" :start-seconds 38.0}]
   :sponsors [{:name "Nebula"}]
   :guests []
   :sponsorships [{:sponsor "Nebula" :timecode "38 seconds"}]
   :chapters good-chapters
   :audio {:lup {:status :verified} :adfree {:status :verified}}
   :doc-count 1 :feed-lup 1 :feed-adfree 1
   :doc-sponsors 1
   :ads-csv? true
   :named-slots ["Nebula"]
   :participants-verified? true})

(deftest meta-check-test
  (testing "a template placeholder is not meta"
    (is (= :pending (p/meta-check {:title "..." :description "..."})))
    (is (= :pending (p/meta-check {:title "Real" :description "..."})))
    (is (= :pending (p/meta-check {:title "Real" :description ""}))))
  (testing "real values pass"
    (is (= :ok (p/meta-check {:title "Real" :description "Also real"})))))

(deftest links-check-test
  (testing "both feeds must match the doc"
    (is (= :ok (p/links-check {:doc-count 14 :feed-lup 14 :feed-adfree 14})))
    (is (= :pending (p/links-check {:doc-count 14 :feed-lup 14 :feed-adfree 13})))
    (is (= :pending (p/links-check {:doc-count 14 :feed-lup 12 :feed-adfree 12})))))

(deftest tags-check-test
  (testing "the house tail alone is partial, not ok"
    (is (= :partial (p/tags-check ["open source" "Linux Unplugged"
                                   "Linux Podcast" "Jupiter Broadcasting"]))))
  (testing "real tags pass; none at all is pending"
    (is (= :ok (p/tags-check (conj (vec (repeat 4 "t")) "extra"))))
    (is (= :pending (p/tags-check [])))))

(deftest chapters-check-test
  (testing "counts without rows are not chapters"
    ;; the exact shape that shipped and lied for two weeks: a map of counts.
    ;; A count-only check sees two maps of equal length and says :ok.
    (is (= :pending (p/chapters-check {:lup {:count 5} :adfree {:count 5}})))
    (is (= :pending (p/chapters-check {:lup nil :adfree nil})))
    (is (= :pending (p/chapters-check {:lup [] :adfree []}))))
  (testing "one feed missing is pending"
    (is (= :pending (p/chapters-check {:lup (:lup good-chapters) :adfree []}))))
  (testing "unequal counts are pending"
    (is (= :pending (p/chapters-check {:lup (:lup good-chapters)
                                       :adfree (take 1 (:adfree good-chapters))}))))
  (testing "a first chapter that is not at 0.00 is pending"
    (is (= :pending (p/chapters-check {:lup [{:name "Intro" :start-seconds 3.0}]
                                       :adfree [{:name "Intro" :start-seconds 0.0}]}))))
  (testing "matching arrays starting at zero pass"
    (is (= :ok (p/chapters-check good-chapters)))))

(deftest audio-check-test
  (testing "both feeds must be verified"
    (is (= :ok (p/audio-check {:lup {:status :verified} :adfree {:status :verified}})))
    (is (= :pending (p/audio-check {:lup {:status :verified} :adfree {:status :pending}})))
    (is (= :pending (p/audio-check {:lup {:status :unknown} :adfree {:status :verified}})))))

(deftest sponsors-check-test
  (is (= :ok (p/sponsors-check {:sponsorships [{:sponsor "A"}] :doc-sponsors 1})))
  (is (= :pending (p/sponsors-check {:sponsorships [] :doc-sponsors 1}))))

(deftest sponsor-times-check-test
  (testing "no CSV means nothing to check against"
    (is (= :pending (p/sponsor-times-check {:ads-csv? false :named-slots ["Nebula"]
                                            :sponsorships [{:sponsor "Nebula" :timecode "38 seconds"}]}))))
  (testing "every named slot needs a timecode"
    (is (= :ok (p/sponsor-times-check {:ads-csv? true :named-slots ["Nebula"]
                                       :sponsorships [{:sponsor "Nebula" :timecode "38 seconds"}]})))
    (is (= :pending (p/sponsor-times-check {:ads-csv? true :named-slots ["Nebula"]
                                            :sponsorships [{:sponsor "Nebula" :timecode ""}]}))))
  (testing "dynamic-only sponsors stay at 0s without holding the payload back"
    (is (= :ok (p/sponsor-times-check {:ads-csv? true :named-slots ["Nebula"]
                                       :sponsorships [{:sponsor "Nebula" :timecode "38 seconds"}
                                                      {:sponsor "Quince" :timecode ""}]})))))

(deftest pending-and-status-test
  (testing "partial counts as pending"
    (let [c (p/checks (assoc good-inputs :tags ["a" "b" "c" "d"]))]
      (is (= :partial (get c :tags)))
      (is (some #{:tags} (p/pending c)))
      (is (= :preliminary (p/status c {:lup false :adfree false})))))
  (testing "all ok is ready, never final"
    (let [c (p/checks good-inputs)]
      (is (= [] (p/pending c)))
      (is (= :ready (p/status c {:lup false :adfree false})))
      (is (= :published (p/status c {:lup true :adfree true}))))))

(deftest build-test
  (testing "a complete input builds a ready payload"
    (let [payload (p/build good-inputs)]
      (is (= :ready (:status payload)))
      (is (false? (:final? payload)))
      (is (= [] (:pending payload)))
      (is (string? (:updated-at payload)))
      (is (p/validate payload))))
  (testing "missing files leave sections pending rather than guessed"
    (let [payload (p/build (assoc good-inputs
                                  :chapters {:lup [] :adfree []}
                                  :audio {:lup {:status :pending} :adfree {:status :pending}}
                                  :ads-csv? false))]
      (is (= :preliminary (:status payload)))
      (is (= [:chapters :audio :sponsor-times] (:pending payload)))
      (is (p/validate payload))))
  (testing "a caller cannot assert its own verdict"
    (let [payload (p/build (assoc good-inputs
                                  :status :published
                                  :final? true
                                  :checks {:meta :ok}))]
      (is (= :ready (:status payload)))
      (is (false? (:final? payload))))))

(deftest validate-test
  (testing "chapters as counts are rejected"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"chapters must be arrays"
                          (p/validate {:chapters {:lup 5 :adfree 5}
                                       :checks (zipmap p/check-keys (repeat :pending))
                                       :pending (vec p/check-keys)
                                       :status :preliminary
                                       :final? false
                                       :published {:lup false :adfree false}}))))
  (testing "status :ready with pending sections is rejected"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"status :ready with pending"
                          (p/validate {:chapters good-chapters
                                       :checks (assoc (zipmap p/check-keys (repeat :ok))
                                                      :audio :pending)
                                       :pending [:audio]
                                       :status :ready
                                       :final? false
                                       :published {:lup false :adfree false}}))))
  (testing ":final? true before publish is rejected"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":final\? must agree"
                          (p/validate {:chapters good-chapters
                                       :checks (zipmap p/check-keys (repeat :ok))
                                       :pending []
                                       :status :ready
                                       :final? true
                                       :published {:lup false :adfree false}}))))
  (testing "a published payload with final? true validates"
    (is (p/validate {:chapters good-chapters
                     :checks (zipmap p/check-keys (repeat :ok))
                     :pending []
                     :status :published
                     :final? true
                     :published {:lup true :adfree true}}))))
