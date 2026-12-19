(ns noblepayne.link-hoarder
  (:gen-class)
  (:require [clojure.java.io :as io]
            [clojure.zip :as zip]
            [cybermonday.core :as markdown]
            [hato.client :as http]
            [hickory.render :as hr]
            [hickory.select :as hs]
            [hickory.zip :as hz]
            [clojure.string :as str]))

(set! *warn-on-reflection* true)

;; From https://github.com/retrogradeorbit/bootleg
(defn- collapse-nested-lists [form]
  (if (and (vector? form) (keyword? (first form)))
    (->> form
         (mapv #(if (seq? %) % [%]))
         (apply concat)
         (into []))
    form))

;; From https://github.com/retrogradeorbit/bootleg
(defn xmlhiccup->xmlparsed [tree]
  (cond
    (string? tree) tree
    (number? tree) (str tree)
    (keyword? tree) (str tree)
    (contains? tree :content) tree
    :else (let [metadata (meta tree)
                tree (collapse-nested-lists tree)
                [tag maybe-attrs & remain] tree
                attrs? (map? maybe-attrs)
                attrs (if attrs? maybe-attrs {})
                content (if attrs? remain (concat [maybe-attrs] remain))]
            (-> {:tag tag
                 :attrs attrs
                 :content (map xmlhiccup->xmlparsed content)}
                (with-meta metadata)))))

(defn inner-content [node]
  (let [content-val (cond
                      (sequential? node) (str/join (map inner-content node))
                      (map? node) (inner-content (:content node))
                      :else (str node))]
    (if (string? content-val)
      (str/trim content-val)
      content-val)))

;; TODO: how to handle bold or other style that makes separate elements than just one blockquote
(defn get-related-blockquote [a-ziploc]
  (let [possible-quote (-> a-ziploc
                           ;; grab next element in tree
                           hs/after-subtree
                           zip/node)
        blockquote? (= (:tag possible-quote) :blockquote)]
    (when blockquote?
      ;; extract blockquote text, which is embedded in a `p`.
      (inner-content possible-quote))))

(defn unescape-markdown
  "Drop markdown backslash escapes from text: a title written with escaped
  brackets around security publishes as [security], not with backslashes.

  Markdown uses a backslash to escape punctuation; the parser keeps it in the
  text node, so the escape would reach the feed. Only punctuation is
  unescaped, so a literal backslash before a word is left alone."
  [s]
  (if (string? s)
    (str/replace s #"\\([^\w\s])" "$1")
    s))

(defn extract-link-data [link-node]
  {:href (-> link-node :attrs :href)
   :title (unescape-markdown (inner-content link-node))})

;; TODO: how to handle multiple? use first?
;; TODO: more distinct signal? Links could be reused.
(defn- after-sponsors-loc
  "Loc just past the SPONSORS block, or nil when there is none."
  [ziploc]
  (when-let [heading (hs/select-next-loc (hs/id "sponsors") ziploc)]
    (when-let [ul (hs/after-subtree heading)]
      (hs/after-subtree ul))))

(defn- find-links-from
  ([current-ziploc] (find-links-from current-ziploc #{"end-links"}))
  ([current-ziploc stop-ids]
   (let [stop-ids (set stop-ids)
         next-link (hs/select-next-loc
                    (hs/tag :a)
                    current-ziploc
                    zip/next
                    (fn [loc]
                      ;; ids live at [:attrs :id]; the parser slugs heading
                      ;; text, so `### End Links` -> "end-links".
                      (or (zip/end? loc)
                          (when-let [id (get-in (zip/node loc) [:attrs :id])]
                            (contains? stop-ids (str id))))))]
     (when next-link
       (lazy-seq (cons next-link
                       (find-links-from (zip/next next-link) stop-ids)))))))

(defn find-links
  "Links to publish.

  Scope is a deliberate design line, not an accident:

    :show (default) - start at `### Show Links`. Everything above it is
                      members-only material, so the public/regular feed gets
                      only what is below the line.
    :all            - start after the SPONSORS block, so heading links and
                      news items above the line are included too. This is the
                      members/bootleg variant.

  Stop markers (heading text -> id, assigned by the markdown parser):

    `### End Links`      - stops BOTH scopes. Use for trailing material that
                           should reach no feed at all.
    `### End Show Links` - stops the :show scope only; :all keeps scanning.
                           Use for post-show links that members should get but
                           the public feed should not.

  Neither marker is required; without one the scan runs to the end of the doc."
  ([initial-ziploc] (find-links initial-ziploc {}))
  ([initial-ziploc {:keys [scope] :or {scope :show}}]
   (let [stop-ids (case scope
                    :all #{"end-links"}
                    #{"end-links" "end-show-links"})
         show-links (hs/select-next-loc (hs/id "show-links") initial-ziploc)
         has-sponsors? (some? (hs/select-next-loc (hs/id "sponsors") initial-ziploc))]
       ;; A renamed or deleted `### Show Links` must not silently promote the
       ;; above-the-line (members-only) material into the public feed. Only
       ;; throw for docs that look like a full show doc, so minimal fixtures
       ;; and non-JB documents still parse.
     (when (and (nil? show-links) has-sponsors?)
       (throw (ex-info "Show notes have a SPONSORS block but no `### Show Links` heading"
                       {:scope scope
                        :hint "the public/members boundary is missing; rename or restore the heading"})))
     (find-links-from
      (case scope
        :all (or (after-sponsors-loc initial-ziploc)
                 show-links
                 initial-ziploc)
        (or show-links initial-ziploc))
      stop-ids))))

(def ^:private tracking-param
  #"(?i)^(utm_[a-z_]+|fbclid|gclid|dclid|msclkid|mc_cid|mc_eid|igshid|si)=")

(defn strip-tracking-params
  "Remove campaign/click tracking params from an absolute URL, keeping every
  other param and the fragment.

  utm_* and friends are noise in show notes, and they leak where a link was
  copied from. Done by string surgery rather than URI parsing so the rest of
  the URL keeps its exact encoding."
  [href]
  (if (and (string? href)
           (re-find #"^https?://" href)
           (str/includes? href "?"))
    (let [[base frag] (str/split href #"#" 2)
          [path query] (str/split base #"\?" 2)
          kept (remove #(re-find tracking-param %) (str/split query #"&"))]
      (str path
           (when (seq kept) (str "?" (str/join "&" kept)))
           (when frag (str "#" frag))))
    href))

(defn normalize-href
  "Prepend https:// to scheme-less hrefs that look like bare domains
  (e.g. connecteninternet.com/discount/Jupiter35), and strip tracking params.

  Fireside drops scheme-less hrefs on save with no error, so without this
  the link silently vanishes from the episode while the scrape insists it
  is there. Leaves relative links, anchors, and explicit schemes alone."
  [href]
  (if (and (string? href)
           (not (re-find #"^[a-zA-Z][a-zA-Z0-9+.-]*:" href))
           (not (str/starts-with? href "/"))
           (not (str/starts-with? href "#"))
           (re-find #"\." href)
           (not (re-find #"\s" href)))
    ;; Add the scheme first: strip-tracking-params only touches absolute URLs.
    (strip-tracking-params (str "https://" href))
    (strip-tracking-params href)))

(defn- dedup-key
  "Identity used to collapse duplicates within one scope.

  A trailing slash is a different href but the same page: the doc routinely
  lists `https://pelican.dev` under a heading and `https://pelican.dev/` in a
  later section, and posting both makes the feed look sloppy. Everything after
  the path (query, fragment) is significant and kept."
  [href]
  (if (string? href)
    (let [m (re-find #"(?i)^(https?://[^/?#]+)([^?#]*)(.*)$" href)]
      (if m
        (str (nth m 1) (str/replace (nth m 2) #"/+$" "") (nth m 3))
        href))
    href))

(defn dedup-links
  "Normalize hrefs, then remove duplicates within this list, preserving
  document order. First occurrence wins, kept with its normalized href — so a
  bare domain and its https:// twin collapse to one link instead of posting
  twice (or dropping once), and a trailing slash does not create a second row.

  Scope is per-list by design: the members set is not deduped against the
  public set, because the two editions are allowed to overlap."
  [links]
  (let [seen (volatile! #{})]
    (vec
     (filter (fn [link]
               (let [href (normalize-href (:href link))
                     k (dedup-key href)]
                 (if (contains? @seen k)
                   false
                   (do (vswap! seen conj k) true))))
             (map #(update % :href normalize-href) links)))))

(defn internal-link?
  "True for links back into the working docs (h.docs.lol).

  Stream Tease and similar are production scaffolding, not show notes, so they
  must never reach a feed - including the members variant, which otherwise
  scans everything above ### Show Links."
  [href]
  (boolean (re-find #"(?i)^https?://h\.docs\.lol/" (str href))))

(defn- url-host
  "Host part of an absolute URL, without credentials, port, or brackets."
  [href]
  (when-let [m (re-find #"(?i)^[a-z][a-z0-9+.-]*://(?:[^@/?#]*@)?(\[[^\]]+\]|[^:/?#]+)" (str href))]
    (-> (second m)
        (str/replace #"^\[|\]$" "")
        str/lower-case)))

(defn private-address?
  "True for links that only resolve on the operator's own network: loopback,
  RFC1918, CGNAT/Tailscale (100.64.0.0/10), link-local, and .local names.

  A Boosts admin page lives on a tailnet IP, so without this the internal URL
  ships to the feed and means nothing to a listener. Same class of mistake as
  h.docs.lol: operator scaffolding that looks like a show link."
  [href]
  (let [h (url-host href)]
    (boolean
     (and h
          (or (= h "localhost")
              (= h "::1")
              (str/ends-with? h ".local")
              (re-matches #"127\.\d{1,3}\.\d{1,3}\.\d{1,3}" h)
              (re-matches #"10\.\d{1,3}\.\d{1,3}\.\d{1,3}" h)
              (re-matches #"192\.168\.\d{1,3}\.\d{1,3}" h)
              (re-matches #"172\.(1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3}" h)
              (re-matches #"169\.254\.\d{1,3}\.\d{1,3}" h)
              (re-matches #"100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d{1,3}\.\d{1,3}" h)
              (str/starts-with? h "fc")
              (str/starts-with? h "fd")
              (str/starts-with? h "fe80"))))))

(defn unpublishable-link?
  "Links that must never reach a feed: internal docs and private addresses."
  [href]
  (or (internal-link? href) (private-address? href)))

(defn extract-links
  ([md-zip] (extract-links md-zip {}))
  ([md-zip opts]
   (dedup-links
    (into []
          (comp
           (map (fn [loc]
                  (let [link-data (extract-link-data (zip/node loc))]
                    (when (and (not (str/starts-with? (str (:title link-data)) "READ:"))
                              ;; A heading like [Part 1]() parses as a link
                              ;; with no href; posting it would push a null URL.
                               (seq (:href link-data))
                               (not (unpublishable-link? (:href link-data))))
                      (assoc link-data :quote (get-related-blockquote loc))))))
           (filter some?))
          (find-links md-zip opts)))))

(defn pick-title?
  "True when a link title carries a Pick-style prefix.

  The feed's jb:pick detection keys on this prefix, so a picks-section link
  without it is invisible downstream even though it publishes fine."
  [title]
  (boolean (re-find #"(?i)^\s*(bonus |double |triple )?pick:" (str title))))

(defn- picks-section-nodes
  "Nodes from after the Picks heading until the next h1/h2."
  [md-zip]
  (if-let [start (hs/select-next-loc (hs/id "picks") md-zip)]
    (loop [loc (zip/next start) acc []]
      (cond
        (zip/end? loc) acc
        (let [n (zip/node loc)]
          (and (map? n) (contains? #{:h1 :h2} (:tag n)))) acc
        :else (recur (zip/next loc) (conj acc (zip/node loc)))))
    []))

(defn picks-section-links
  "Every link under the Picks heading, in document order (picks and the
  supporting links beneath them)."
  [md-zip]
  (->> (picks-section-nodes md-zip)
       (filter #(and (map? %) (= :a (:tag %))))
       (mapv extract-link-data)))

(defn pick-audit
  "Audit the Picks section against the feed contract.

  A pick is a heading-level link (the ### line). Every one must carry a
  Pick-style prefix, because the feed's jb:pick detection keys on it.
  Bullets under a pick (repo, Flathub, references) are supporting links and
  are exempt. Also requires exactly one prefixed link per pick.

  Returns {:picks [titles] :prefixed [titles] :unprefixed [titles] :ok? bool}."
  [md-zip]
  (let [nodes (picks-section-nodes md-zip)
        title (fn [a] (str/trim (str (inner-content a))))
        heading-links (->> nodes
                           (filter #(and (map? %) (= :h3 (:tag %))))
                           (mapcat #(hs/select (hs/tag :a) %)))
        picks (mapv title heading-links)
        prefixed (->> nodes
                      (filter #(and (map? %) (= :a (:tag %))))
                      (map title)
                      (filter pick-title?)
                      vec)
        unprefixed (->> picks (remove pick-title?) vec)]
    {:picks picks
     :prefixed prefixed
     :unprefixed unprefixed
     :ok? (and (empty? unprefixed)
               (= (count picks) (count prefixed)))}))

(defn unprefixed-picks
  "Picks-section heading links whose titles lack a Pick: prefix."
  [md-zip]
  (map (fn [t] {:title t}) (:unprefixed (pick-audit md-zip))))

(defn extract-guest-data [link-node]
  {:name (unescape-markdown (inner-content link-node))
   :href (-> link-node :attrs :href)
   :img (-> link-node :attrs :title)
   :role "guest"
   :bio nil})

(defn find-guests
  ([initial-ziploc]
   (find-guests initial-ziploc
                (or (hs/select-next-loc (hs/id "show-guests") initial-ziploc)
                    (hs/select-next-loc (hs/id "guest-profiles") initial-ziploc)
                    (hs/select-next-loc (hs/id "guests") initial-ziploc)
                    initial-ziploc)))
  ([_ current-ziploc]
   (let [next-link (hs/select-next-loc
                    (hs/tag :a)
                    current-ziploc
                    zip/next
                    #(or (zip/end? %)
                         ((hs/id :end-guests) %)))]
     (when next-link
       (lazy-seq (cons
                  next-link
                  (find-guests (zip/next next-link))))))))

(defn extract-guests [md-zip]
  (into []
        (comp
         (map (fn [loc]
                (let [guest-data (extract-guest-data (zip/node loc))]
                  (when (seq (:name guest-data))
                    (assoc guest-data :bio (get-related-blockquote loc))))))
         (filter some?))
        (find-guests md-zip)))

(defn- node-text
  "All text under a hiccup node, joined with single spaces. Inline markup
  (strong, em, code) becomes plain text: the sponsor blurb is stored as one
  plain string."
  [node]
  (cond
    (string? node) node
    (map? node) (str/join " " (map node-text (:content node)))
    (sequential? node) (str/join " " (map node-text node))
    :else ""))

(defn- tidy-text
  "Collapse whitespace, and drop the space node-text inserts before
  punctuation, so UNPLUGGED . becomes UNPLUGGED."
  [s]
  (-> (str s)
      (str/replace #"\s+" " ")
      (str/replace #"\s+([,.;:!?])" "$1")
      (str/trim)))

(defn- sponsors-list
  "The sponsor list (ul or ol) that follows the SPONSORS heading, or nil."
  [md-zip]
  (when-let [loc (hs/select-next-loc (hs/id "sponsors") md-zip)]
    (let [node (zip/node (hs/after-subtree loc))]
      (when (#{:ul :ol} (:tag node)) node))))

(defn- strip-name-prefix
  "Drop a leading sponsor name (and optional colon or dash) from a blurb.

  Only a whole word matches, so a sponsor named Secure does not mangle
  Securely connect to your files. The site renders the sponsor title as a
  heading above the message, so a blurb that opens with its own name reads
  as a stutter, e.g. Incogni Incogni: ..."
  [body name]
  (if (str/blank? name)
    body
    (let [pattern (re-pattern (str "^" (java.util.regex.Pattern/quote name)
                                   "(?::|\\s|$)"))]
      (loop [body (str/trim body)]
        (if (re-find pattern body)
          (let [rest (-> (str/replace-first body pattern "")
                         (str/replace #"^[\u2014\u2013-]\s*" "")
                         str/trim)]
            (if (= rest body) body (recur rest)))
          body)))))

(defn- code-block?
  "True when a list item child is the Code: paragraph, rather than a blurb
  that merely contains inline code."
  [node]
  (boolean (re-find #"(?i)^\s*code\b" (node-text node))))

(def ^:private inline-code-re
  "Promo code named inside the blurb rather than a **Code:** paragraph.

  Editors write both shapes. 696's Quince entry said \"use code linuxunplugged\"
  mid-sentence, so the labelled-paragraph rule found nothing and the scrape
  under-reported a code the Fireside campaign carried. Kept conservative: the
  word code must be present, the token must not be an ordinary English word,
  and a colon form (`use code: SAVE20`) is accepted. A review found the first
  version captured prose: \"with code review tools\" -> review, \"use code
  today\" -> today."
  #"(?i)\b(?:use|with|enter|apply)\s+(?:the\s+)?(?:promo\s+)?code\s*(?::\s*|\s+)`?([A-Za-z0-9][A-Za-z0-9_-]{1,40})`?")

(def ^:private inline-code-stopwords
  "Words that follow \"code\" in ordinary prose. Without this the regex reads
  \"with code review tools\" as a promo code called review."
  #{"review" "reviews" "reviewed" "reviewing" "scan" "scans" "scanner"
    "scanning" "today" "tomorrow" "yesterday" "now" "then" "here" "there"
    "to" "for" "that" "this" "these" "those" "and" "or" "but" "is" "are"
    "was" "were" "be" "been" "when" "if" "so" "as" "at" "in" "on" "of"
    "with" "without" "the" "a" "an" "any" "all" "your" "you" "we" "they"
    "it" "please" "below" "above" "following" "works" "work" "quality"
    "base" "bases" "path" "paths" "line" "lines"})

(defn inline-promo-code
  "Promo code named inline in a blurb, or nil.

  Conservative on purpose: a false positive writes a bogus :promo-code into the
  record and, on sponsor creation, into Fireside."
  [blurb]
  (let [token (some-> (re-find inline-code-re (str blurb)) second)]
    (when (and token
               (> (count token) 2)
               (not (contains? inline-code-stopwords (str/lower-case token))))
      token)))

(defn extract-sponsors
  "Sponsors from the #### SPONSORS block, as
  [{:name <Fireside sponsor title> :url :blurb :code}].

  Shape per list item: a linked name, the blurb, then an optional
  **Code:** CODE paragraph. The code paragraph is found by its label and
  dropped whole, so inline code inside a blurb is left alone. Items whose
  name is not a link are skipped: the name must be linked to reach Fireside.
  A doc with no SPONSORS block yields []."
  [md-zip]
  (if-let [ul (sponsors-list md-zip)]
    (->> (:content ul)
         ;; Direct children only: a nested <ul> inside an item is not a
         ;; sponsor and its links must not become phantom entries.
         (filter #(= :li (:tag %)))
         (keep (fn [li]
                 (let [children (:content li)
                       a (first (hs/select (hs/tag :a) li))
                       href (some-> a (get-in [:attrs :href]) str/trim)
                       name (some-> a node-text str/trim)
                       code-par (first (filter code-block? children))
                       blurb-children (remove #(or (= % code-par)
                                                   (#{:ul :ol} (:tag %)))
                                              children)
                       code (when code-par
                              (or (some-> (first (hs/select (hs/tag :code) code-par))
                                          node-text str/trim)
                                  (-> (node-text code-par)
                                      (str/replace #"(?i)^\s*code\s*:?\s*" "")
                                      tidy-text)))]
                   (when (and (seq name) (seq href))
                     {:name name
                      :url href
                      :blurb (-> (node-text blurb-children)
                                 tidy-text
                                 (strip-name-prefix name))
                      ;; A labelled Code: paragraph wins; otherwise take a
                      ;; code named inline so the record does not under-report
                      ;; what the Fireside campaign actually carries.
                      :code (or (when (seq code) code)
                                (inline-promo-code (-> (node-text blurb-children)
                                                       tidy-text
                                                       (strip-name-prefix name))))}))))
         vec)
    []))

(defn- heading-node? [node]
  (and (map? node)
       (some? (:tag node))
       (boolean (re-find #"^h[1-6]$" (name (:tag node))))))

(defn- extract-single-meta
  "Value of a #### Field section.

  Returns nil when the field is empty: an empty section is followed by the
  next heading, and reading that heading as the value turned a blank GUID into
  the literal string Guests."
  [md-zip id]
  (let [id-name (name id)]
    (when-let [ziploc (hs/select-next-loc (hs/id id-name) md-zip)]
      (let [node (zip/node (hs/after-subtree ziploc))]
        (when-not (heading-node? node)
          (let [val (inner-content (xmlhiccup->xmlparsed node))]
            (if (string? val) (str/trim val) val)))))))

(defn dedupe-tags
  "Remove duplicate tags case-insensitively, preserving order. First
  occurrence wins, keeping its original casing.

  The doc carries both \"Linux Podcast\" and \"Linux podcast\", and
  exact-match distinct keeps both — Fireside then shows the tag twice."
  [tags]
  (let [seen (volatile! #{})]
    (vec
     (filter (fn [t]
               (let [k (str/lower-case t)]
                 (if (contains? @seen k)
                   false
                   (do (vswap! seen conj k) true))))
             tags))))

(defn extract-metadata [md-zip]
  {:guid (extract-single-meta md-zip :guid)
   :show (extract-single-meta md-zip :show)
   :episode (extract-single-meta md-zip :episode)
   :title (extract-single-meta md-zip :title)
   :description (extract-single-meta md-zip :description)
   :tags (->> (extract-single-meta md-zip :tags)
              (#(str/split % #","))
              (map str/trim)
              (filter seq)
              dedupe-tags
              ;; Reverse to match Fireside display order (Fireside reverses on ingest)
              reverse
              (str/join ", "))})

(defn fix-hdocs-url
  "Convert h.docs.lol links to markdown download version
   for convenience."
  [url]
  (let [parsed-url (io/as-url url)
        protocol (.getProtocol parsed-url)
        host (.getHost parsed-url)
        path (.getPath parsed-url)]
    (if (= host "h.docs.lol")
      ;; drop query params and add /download to the path
      (str protocol "://" host path "/download")
      url)))

(defn fetch-markdown [url]
  (let [content (if (and (string? url) (-> url io/as-file .exists))
                  ;; read from local filesystem
                  (slurp url)
                  ;; read via http
                  (-> url fix-hdocs-url http/get :body))]
    (-> content
        markdown/parse-body
        xmlhiccup->xmlparsed
        hz/hickory-zip)))

(defn parse-data-from-markdown
  ([mdzip] (parse-data-from-markdown mdzip {}))
  ([mdzip opts]
   (assoc (extract-metadata mdzip)
          :links
          (extract-links mdzip opts)
          :guests
          (extract-guests mdzip)
          :sponsors
          (extract-sponsors mdzip))))

(defn -main
  "Invoke me with clojure -M -m noblepayne.link-hoarder

  Options: :scope :show (default) or :all for the members variant."
  ([url] (-main url {}))
  ([url opts]
   (-> url
       fetch-markdown
       (parse-data-from-markdown opts)
       #_pprint/pprint)))

(defn grab-link-data [doc-url]
  (->> doc-url
       fetch-markdown
       extract-links))

(declare preview-markdown)

(defn- strip-nils
  "Remove nil values and flatten seqs from hiccup form for hickory rendering."
  [form]
  (cond
    (nil? form) nil
    (string? form) form
    (number? form) form
    (keyword? form) form
    (vector? form) (let [tag (first form)
                         maybe-attrs (second form)
                         attrs? (map? maybe-attrs)
                         content (if attrs? (drop 2 form) (drop 1 form))
                         cleaned (vec
                                  (mapcat
                                   (fn [child]
                                     (cond
                                       (nil? child) nil
                                       (vector? child) [(strip-nils child)]
                                       (seq? child) (keep strip-nils child)
                                       :else [child]))
                                   content))]
                     (if attrs?
                       (into [tag maybe-attrs] cleaned)
                       (into [tag] cleaned)))
    (seq? form) (vec (keep strip-nils form))
    :else form))

(defn- render-hiccup [form]
  (hr/hiccup-to-html [(strip-nils form)]))

(defn- preview-full [data]
  (let [guest-count (count (:guests data))
        link-count (count (:links data))
        md (preview-markdown data :episode)
        hiccup [:article
                [:header {:class "episode-header"}
                 [:h1 (:title data)]
                 [:div {:class "episode-meta"}
                  [:span [:strong "Show: "] (:show data)]
                  [:span [:strong "Episode: "] (:episode data)]]
                 (when (:guid data) [:p {:class "guid"} (str "GUID: " (:guid data))])]
                [:section {:class "description"} (:description data)]
                (when (seq (:tags data))
                  [:div {:class "tags"}
                   (for [t (str/split (:tags data) #",\s*")]
                     [:span t])])
                (when (pos? guest-count)
                  [:section {:class "guests"}
                   [:h2 (str "Guests (" guest-count ")")]
                   [:table
                    [:thead [:tr [:th "Name"] [:th "URL"] [:th "Bio"]]]
                    [:tbody
                     (for [g (:guests data)]
                       [:tr
                        [:td (:name g)]
                        [:td (if (:href g) [:a {:href (:href g) :target "_blank" :rel "noopener noreferrer"} (:href g)] "-")]
                        [:td (or (:bio g) "-")]])]]])
                [:section {:class "links-section"}
                 [:h2 (str "Links (" link-count ")")]
                 [:table
                  [:thead [:tr [:th "Title"] [:th "URL"] [:th "Quote"]]]
                  [:tbody
                   (for [l (:links data)]
                     [:tr
                      [:td (:title l)]
                      [:td [:a {:href (:href l) :target "_blank" :rel "noopener noreferrer"} (:href l)]]
                      [:td (or (:quote l) "-")]])]]]
                [:section {:class "markdown-section"}
                 [:h2 "Markdown"]
                 [:p
                  [:button {:id "copyMarkdown" :onclick "copyMarkdown()"} "Copy Markdown"]
                  [:button {:id "downloadMarkdown" :onclick "downloadMarkdown()"} "Download Markdown"]]
                 [:textarea {:id "markdown" :style "display:none"} md]
                 [:pre {:id "markdown-source"} [:code md]]]]]
    (str "<!DOCTYPE html><html><head><meta charset='UTF-8'><title>Link Hoarder</title>"
         "<link rel='stylesheet' href='https://unpkg.com/@picocss/pico@2/css/pico.min.css'>"
         "<script>document.documentElement.classList.add('dark')</script>"
         "<style>"
         "main { max-width: 1000px; margin: 0 auto; padding: 1rem; } "
         ".episode-header { border-bottom: 1px solid var(--pico-muted-border-color); margin-bottom: 1.5rem; } "
         ".episode-meta span { margin-right: 1.5rem; } "
         ".tags span { background: var(--pico-muted-background); padding: 2px 8px; border-radius: 4px; margin-right: 6px; font-size: 0.8rem; border: 1px solid var(--pico-muted-border-color); } "
         "#markdown-source { margin-top: 1rem; padding: 1rem; background: var(--pico-background-color); border: 1px solid var(--pico-muted-border-color); border-radius: 4px; overflow-x: auto; font-family: monospace; font-size: 0.875rem; white-space: pre-wrap; } "
         "</style></head><body><main>"
         (render-hiccup hiccup)
         "</main><script>"
         "function downloadTextArea(textAreaId, fileName) {"
         "  const textArea = document.getElementById(textAreaId);"
         "  const blob = new Blob([textArea.value], { type: 'text/plain' });"
         "  const url = URL.createObjectURL(blob);"
         "  const a = document.createElement('a');"
         "  a.href = url; a.download = fileName || 'download.txt';"
         "  document.body.appendChild(a); a.click(); document.body.removeChild(a); URL.revokeObjectURL(url);"
         "}"
         "function downloadMarkdown() { downloadTextArea('markdown', 'episode-links.md'); }"
         "function copyMarkdown() {"
         "  const md = document.getElementById('markdown').value;"
         "  navigator.clipboard.writeText(md).then(() => {"
         "    const btn = document.getElementById('copyMarkdown');"
         "    const old = btn.textContent; btn.textContent = 'Copied!';"
         "    setTimeout(() => btn.textContent = old, 1500);"
         "  });"
         "}"
         "</script></body></html>")))

(defn preview-markdown
  "Generate markdown preview from data.
  Format: :episode (with ##### Episode Links header), :plain (just links)"
  ([data]
   (preview-markdown data :episode))
  ([data format]
   (let [header (case format
                  :episode "##### Episode Links\n"
                  "")
         links-str (str/join "\n"
                             (for [l (:links data)]
                               (let [link-line (str "* [" (:title l) "](" (:href l) ")")]
                                 (if (seq (:quote l))
                                   (str link-line "\n  > " (:quote l))
                                   link-line))))]
     (str header links-str "\n"))))

(defn- preview-links [data]
  (let [hiccup [:article
                [:h1 "Links"]
                [:ul {:style "padding-left: 0;"}
                 (for [l (:links data)]
                   [:li {:style "list-style: none; margin-bottom: 1rem;"}
                    [:a {:href (:href l) :target "_blank" :rel "noopener noreferrer"} (:title l)]
                    (when (seq (:quote l))
                      [:blockquote {:style "margin-top: 0.5rem;"} (:quote l)])])]]]
    (str "<!DOCTYPE html><html><head><meta charset='UTF-8'><title>Links</title>"
         "<link rel='stylesheet' href='https://unpkg.com/@picocss/pico@2/css/pico.min.css'>"
         "<script>document.documentElement.classList.add('dark')</script>"
         "<style>main { max-width: 800px; margin: 0 auto; padding: 1rem; }</style>"
         "</head><body><main>"
         (render-hiccup hiccup)
         "</main></body></html>")))

(defn preview
  "Generate HTML preview string from parsed data.
  Supported formats: :full (default), :links"
  ([data]
   (preview data :full))
  ([data format]
   (let [fmt (or format :full)]
     (case fmt
       :links (preview-links data)
       (preview-full data)))))

(defn- preview-stem
  "Filename stem for a preview. A placeholder GUID (\"...\") is not a
  filename, so fall back to the episode number to keep the file identifiable."
  [{:keys [guid episode]}]
  (or (when (and guid (not (re-matches #"[.\s]*" (str guid)))) guid)
      (when episode (str "ep" episode))
      "episode"))

(defn save-preview
  "Save HTML preview to /dev/shm/link-hoarder-{guid}.html.
  Returns file:// URL for easy access.
  Supported formats: :full (default), :links"
  ([data]
   (save-preview data :full))
  ([data format]
   (let [filename (str "link-hoarder-" (preview-stem data) ".html")
         path (str "/dev/shm/" filename)]
     (spit path (preview data format))
     (str "file://" path))))

(defn save-markdown
  "Save markdown preview to /dev/shm/episode-links-{guid}.md.
  Returns file:// URL.
  Format: :episode (default, with header), :plain (just links)"
  ([data]
   (save-markdown data :episode))
  ([data format]
   (let [filename (str "episode-links-" (preview-stem data) ".md")
         path (str "/dev/shm/" filename)]
     (spit path (preview-markdown data format))
     (str "file://" path))))

(defn- escape-html
  "Minimal HTML text escaping for the preview title. The ampersand goes first."
  [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")))

(defn- preview-page-title [data]
  (let [{:keys [show episode title]} data]
    (escape-html (str/join " " (remove str/blank? [show episode (str "— " title)])))))

(defn preview-rendered
  "Generate mobile-friendly feed-style preview (Hiccup -> HTML)."
  [data]
  (let [{:keys [title show episode description tags links guests guid]} data
        hiccup [:article
                [:header {:class "episode-header"}
                 [:h1 title]
                 [:div {:class "episode-meta"}
                  [:span show]
                  [:span (str "Episode " episode)]]
                 (when guid [:p {:class "guid"} (str "GUID: " guid)])]
                [:section {:class "description"} description]
                (when (seq (:sponsors data))
                  [:section {:class "sponsors"}
                   [:h2 (str "Sponsors (" (count (:sponsors data)) ")")]
                   [:div {:class "sponsor-grid"}
                    (for [sp (:sponsors data)]
                      [:div {:class "sponsor-card"}
                       [:div {:class "sponsor-head"}
                        [:a {:href (:url sp) :target "_blank" :rel "noopener noreferrer"}
                         (:name sp)]
                        (when (:code sp)
                          [:span {:class "sponsor-code"} (str "code " (:code sp))])]
                       [:p (:blurb sp)]])]])
                (when (and tags (not (str/blank? tags)))
                  [:div {:class "tags"}
                   (for [t (str/split tags #",\s*")]
                     [:span t])])
                (when (pos? (count guests))
                  [:section {:class "guests"}
                   [:h2 "Guests"]
                   [:div {:class "guest-grid"}
                    (for [g guests]
                      [:div {:class "guest-card"}
                       [:img {:src (or (:img g) "https://www.jupiterbroadcasting.com/images/people/guest.jpg")
                              :alt (:name g)}]
                       [:a {:href (:href g) :target "_blank" :rel "noopener noreferrer"} (:name g)]])]])
                [:section {:class "links-section"}
                 [:h2 (str "Links (" (count links) ")")]
                 [:ul {:style "padding-left: 0;"}
                  (for [l links]
                    [:li {:class "link-item", :style "list-style: none; margin-bottom: 1.25rem;"}
                     [:div {:class "link-title"}
                      [:a {:href (:href l) :title (:title l) :target "_blank" :rel "nofollow noopener noreferrer" :style "text-decoration: none; font-weight: bold;"} (:title l)]
                      (when (:quote l) [:span {:class "link-sep"} " — "])]
                     (when (:quote l)
                       [:div {:class "link-quote"} (:quote l)])])]]]]
    (str "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"UTF-8\">"
         "<title>" (preview-page-title data) "</title>"
         "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">"
         "<link rel=\"stylesheet\" href=\"https://unpkg.com/@picocss/pico@2/css/pico.min.css\">"
         "<script>document.documentElement.classList.add('dark')</script>"
         "<style>"
         "main { max-width: 1000px; margin: 0 auto; padding: 1rem; } "
         "@media (max-width: 1000px) { main { max-width: 100%; } } "
         ".episode-header { border-bottom: 1px solid var(--pico-muted-border-color); margin-bottom: 1rem; padding-bottom: 0.5rem; } "
         ".episode-meta span { margin-right: 1rem; color: var(--pico-muted-color); font-size: 0.9rem; } "
         ".guid { font-family: monospace; font-size: 0.75rem; color: var(--pico-muted-color); } "
         ".sponsors { margin: 1rem 0; } "
         ".sponsor-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(260px, 1fr)); gap: 0.75rem; } "
         ".sponsor-card { border: 1px solid var(--pico-muted-border-color); border-radius: 6px; padding: 0.75rem; } "
         ".sponsor-head { display: flex; justify-content: space-between; align-items: baseline; gap: 0.5rem; font-weight: bold; } "
         ".sponsor-code { font-family: monospace; font-size: 0.75rem; color: var(--pico-muted-color); } "
         ".sponsor-card p { margin: 0.4rem 0 0; font-size: 0.9rem; color: var(--pico-muted-color); } "
         ".tags { margin: 1rem 0; } "
         ".tags span { background: var(--pico-muted-background); padding: 2px 8px; border-radius: 4px; margin-right: 6px; font-size: 0.8rem; border: 1px solid var(--pico-muted-border-color); color: var(--pico-color); } "
         ".guest-grid { display: flex; flex-wrap: wrap; gap: 1rem; } "
         ".guest-card { display: flex; align-items: center; } "
         ".guest-card img { width: 40px; height: 40px; border-radius: 50%; margin-right: 8px; border: 1px solid var(--pico-muted-border-color); } "
         ".link-title { margin-bottom: 0.25rem; line-height: 1.2; } "
         ".link-sep { color: var(--pico-muted-color); font-weight: normal; } "
         ".link-quote { color: var(--pico-muted-color); font-size: 0.95rem; font-style: italic; padding-left: 1rem; border-left: 2px solid var(--pico-muted-border-color); margin-top: 0.25rem; } "
         "</style></head><body><main>"
         (render-hiccup hiccup)
         "</main></body></html>")))

(defn save-preview-rendered
  "Save feed-style HTML preview to
  /dev/shm/link-hoarder-rendered-{guid}[-{suffix}].html.

  Options: :suffix, e.g. \"members\" so the public and members scrapes of the
  same episode do not overwrite each other."
  ([data] (save-preview-rendered data {}))
  ([data {:keys [suffix]}]
   (let [stem (str "link-hoarder-rendered-"
                   (preview-stem data)
                   (when suffix (str "-" suffix)))
         path (str "/dev/shm/" stem ".html")]
     (spit path (preview-rendered data))
     (str "file://" path))))

(comment

  ;; Weekly scrape scratch: set DOC-URL, eval top to bottom.
  ;; data is the shared var the fireside comment block reads.
  ;; (687 values kept as a working example — replace per episode.)
  (def DOC-URL "https://h.docs.lol/d81Y_BKPSaSOvgMMMk3qKw?both")
  (def data (-main DOC-URL))

  data
  ;; ads feed
  (def ads-data (-> data
                    (assoc :podcast "linuxunplugged")
                    (assoc :guid "c77dd843-0a44-4dec-9439-6e7a78f340a6")))
  ;; adfree feed (guid never comes from the doc — always override)
  (def adfree-data (-> data
                       (assoc :podcast "adfree")
                       (assoc :guid "12359b43-105b-4997-926c-b5eb2d9f8b27")))

  (save-preview ads-data)
  (save-markdown ads-data)
  (save-preview-rendered ads-data)

  (spit "/tmp/data" ads-data)

  ;; compat: fireside scratch reads bare `data` (= ads feed)
  (def data ads-data))
