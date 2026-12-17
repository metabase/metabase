(ns metabase-enterprise.metabot.doctor.docs
  "The Metabase docs that the doctor searches and reads, for the version of this instance.

  The EE uberjar holds the docs of the commit that it is built from, in the resource folder `bundled-docs`. The build
  bundles each Markdown file of `docs/`, and this namespace selects the pages ([[excluded-prefixes]],
  [[snippet-path?]]). When Metabase runs from source, the doctor reads the repo's `docs/` folder.

  The search ranks sections, not whole pages: each heading of level 2 to 6 starts a section. A hit names its section as
  `path#anchor`, so the model can read that section directly. The index is built once, on first use, and stays in
  memory."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.metabot.doctor.stemmer :as stemmer]
   [metabase.config.core :as config]
   [metabase.global-system.system :as system]
   [metabase.util :as u]
   [metabase.util.files :as u.files]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.yaml :as yaml])
  (:import
   (java.io IOException)
   (java.net URLDecoder)
   (java.nio.charset StandardCharsets)
   (java.nio.file FileVisitOption Files Path)
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Reading pages ------------------------------------------------

(def ^:private bundle-dir
  "The resource folder of the docs in the uberjar."
  "bundled-docs")

(def ^:private excluded-prefixes
  "The parts of `docs/` that are not about using Metabase: contributing to it, and the scripts of the docs site."
  ["developers-guide/" "util/" "CONTRIBUTING.md"])

(defn- doc-path?
  "True for a doc file, by its path from the docs root. The `node_modules` folders that a script of the docs can leave
  in a source checkout are not docs."
  [^String relative-path]
  (and (str/ends-with? relative-path ".md")
       (not-any? #(str/starts-with? relative-path %) excluded-prefixes)
       (not (re-find #"(^|/)node_modules/" relative-path))))

(defn- snippet-path?
  "True for a file in a `snippets` folder. Such a file is not a page of the docs site: pages add its text with an
  `include_file` tag."
  [path]
  (boolean (re-find #"(^|/)snippets/" path)))

(defn- read-doc-file
  "The text of the doc file `p`, with `\\n` line ends. Nil, with a warning, when the file cannot be read, for example
  because it is not UTF-8."
  [^Path p relative-path]
  (try
    (str/replace (Files/readString p) "\r\n" "\n")
    (catch IOException e
      (log/warnf e "The doctor cannot read the doc file %s" relative-path)
      nil)))

(defn- read-md-tree
  "`{relative-path text}` for each doc file under `root`: the pages and the snippets that they include."
  [^Path root]
  (with-open [stream (Files/walk root (u/varargs FileVisitOption))]
    (into {}
          (keep (fn [^Path p]
                  (let [relative-path (str/replace (str (.relativize root p)) "\\" "/")]
                    (when (and (u.files/regular-file? p)
                               (doc-path? relative-path))
                      (some->> (read-doc-file p relative-path) (vector relative-path))))))
          (iterator-seq (.iterator stream)))))

(defn- read-bundle
  "[[read-md-tree]] of the resource folder [[bundle-dir]], or nil when there is no such resource."
  []
  (when (io/resource bundle-dir)
    (u.files/with-open-path-to-resource [root bundle-dir]
      (read-md-tree root))))

(defn- read-files
  "The text of each doc file, from the repo's `docs/` when Metabase runs from source, else from the uberjar. An empty
  map when neither has docs."
  []
  (let [repo-docs (io/file "docs")]
    (if (and (not (u.files/running-from-jar?)) (.isDirectory repo-docs))
      (read-md-tree (.toPath repo-docs))
      (or (read-bundle) {}))))

;;; ------------------------------------------------ Parsing pages ------------------------------------------------

(defn- render-plans-blockquote
  "The text of the docs site's plans blockquote, for the attributes of its Liquid include tag."
  [attributes]
  (let [feature (or (second (re-find #"feature=\"([^\"]*)\"" attributes)) "This feature")
        plural? (str/includes? attributes "is_plural=true")]
    (str "> " feature (if plural? " are" " is") " only available on Pro and Enterprise plans"
         (when (re-find #"self-hosted-only=\"[^\"]+\"" attributes) " (only on self-hosted plans)")
         ".")))

(defn- plans-line?
  "True when `line` is a plans blockquote from [[render-plans-blockquote]]. Spaces at the end of `line` do not
  change the result."
  [line]
  (boolean (re-matches #"> .* only available on Pro and Enterprise plans( \(only on self-hosted plans\))?\.\s*"
                       line)))

(def ^:private include-file-re
  "An `include_file` tag, with its attributes."
  #"\{%-?\s*include_file\s([^%]*?)-?%\}")

(defn- included-path
  "The path from the docs root of the Markdown file that an `include_file` tag with `attributes` names in the page at
  `path`, or nil when the tag names another kind of file."
  [path attributes]
  (when-let [[_ included] (re-find #"\"\{\{\s*dirname\s*\}\}/([^\"]+\.md)\"" attributes)]
    (str (second (re-find #"^(.*/)" path)) included)))

(defn- included-markdown
  "The Markdown that an `include_file` tag with `attributes` adds to the page at `path`: the included file, or only
  its part between the `snippet` markers when the tag names a snippet. Nil when the tag does not include a Markdown
  file of `files`. The other files that the tag includes are code samples of the SDK."
  [files path attributes]
  (when-let [included (included-path path attributes)]
    (let [snippet-name (second (re-find #"snippet=\"([^\"]+)\"" attributes))
          text         (some-> (get files included) yaml/split-frontmatter second)]
      (if (and text snippet-name)
        (second (re-find (re-pattern (str "(?s)<!-- \\[<snippet " (Pattern/quote snippet-name) ">\\] -->\n?"
                                          "(.*?)\n?<!-- \\[<endsnippet " (Pattern/quote snippet-name) ">\\] -->"))
                         text))
        text))))

(defn- render-liquid
  "`text` of the page at `path` with the Liquid tags of the docs site rendered or removed. The plans blockquote says
  that a feature needs a paid plan, so it becomes text. An `include_file` tag of a Markdown file of `files` becomes
  the text of that file, such as the attribute tables of the embedding docs. Other tags (`raw`, YouTube videos, SDK
  code samples) are removed."
  [files path text]
  ;; The other tags hold nothing that the model can use.
  (-> text
      (str/replace include-file-re
                   (fn [[_ attributes]] (or (included-markdown files path attributes) "")))
      (str/replace #"\{%-?\s*include\s+plans-blockquote\.html([^%]*?)-?%\}"
                   (fn [[_ attributes]] (render-plans-blockquote attributes)))
      (str/replace #"\{%.*?%\}" "")))

(defn- resolve-link
  "The path from the docs root of `link`, a relative link in the page at `path`: `../databases/sync.md` in
  `questions/start.md` gives `databases/sync.md`. Nil when `link` goes above the docs root."
  [path link]
  (loop [parts (pop (str/split path #"/")), [part & more] (str/split link #"/")]
    (cond
      (nil? part)       (str/join "/" parts)
      (#{"." ""} part)  (recur parts more)
      (= ".." part)     (when (seq parts) (recur (pop parts) more))
      :else             (recur (conj parts part) more))))

(defn- root-links
  "`text` of the page at `path` with each relative link to a page (`.md` or `.html`), inline (`[Name](../x.md#a)`) or
  as a reference (`[label]: ../x.md`), as the path from the docs root, and each link to a section of the same page
  (`[Name](#a)`) as `path#a`, so that `read_doc` accepts the links of the text that it returns."
  [path text]
  (-> text
      (str/replace #"(?m)(\]\(|^\[[^\]\n]+\]:[ \t]*)((?![a-z]+:|/)[^\s)#]+\.(?:md|html))(?=[#)\s]|$)"
                   (fn [[match prefix link]]
                     (if-let [resolved (resolve-link path link)]
                       (str prefix resolved)
                       match)))
      (str/replace #"(?m)(\]\(|^\[[^\]\n]+\]:[ \t]*)#"
                   (fn [[_ prefix]] (str prefix path "#")))))

(defn- compact-table-rows
  "`text` with the alignment padding of its Markdown table rows removed: runs of spaces become one space, and the
  dashes of a delimiter row become `---`. The cells keep their text."
  [text]
  (str/replace text #"(?m)^[ \t]*\|.*$"
               (fn [row]
                 (-> row
                     (str/replace #" {2,}" " ")
                     (str/replace #"-{3,}" "---")))))

(defn- frontmatter-title
  "The `title` of the frontmatter of the page at `path`, or nil. Frontmatter that is not valid YAML gives nil and a
  warning, so one bad page does not stop the index."
  [path frontmatter]
  (try
    (some-> frontmatter yaml/parse-string :title str not-empty)
    (catch Exception e
      (log/warnf e "The doctor cannot read the frontmatter of the doc page %s" path)
      nil)))

(def ^:private heading-re
  "A Markdown heading of level 1 to 6, with an optional explicit anchor (`## Name {#anchor}`)."
  #"^(#{1,6})\s+(.+?)\s*(?:\{#([^}]+)\})?\s*#*\s*$")

(defn- heading-text
  "The text of a heading without Markdown links, code marks and emphasis marks: `[Name](url)`, `[Name][label]` and
  `[Name][]` give `Name`, and `_Name_`, `*Name*` and `**Name**` give `Name`. A `_` in a word, as in `MB_DB_TYPE`,
  stays."
  [heading]
  (-> heading
      (str/replace #"\[([^\]]*)\](?:\([^)]*\)|\[[^\]]*\])" "$1")
      (str/replace "`" "")
      (str/replace #"(?<![A-Za-z0-9_])_([^_]+)_(?![A-Za-z0-9_])" "$1")
      (str/replace #"\*{1,2}([^*]+)\*{1,2}" "$1")
      str/trim))

(defn- auto-anchor
  "The anchor that the docs site (github-slugger) gives the text of a heading: lower case, only letters (also letters
  that are not ASCII, such as `ã`), digits, spaces, `_` and `-`, and spaces as `-`."
  [text]
  (-> (u/lower-case-en text)
      (str/replace #"[^\p{L}\p{M}\p{N}\p{Pc} -]" "")
      (str/replace " " "-")))

(mr/def ::heading
  "A heading of a page, from [[headings]]."
  [:map {:closed true}
   [:line    :int]
   [:level   [:int {:min 1, :max 6}]]
   [:heading :string]
   [:anchor  :string]])

(mu/defn- headings :- [:sequential ::heading]
  "The headings of `lines` outside code blocks, in order, each as `{:line index, :level n, :heading text, :anchor a}`.
  A repeated anchor gets `-1`, `-2` and so on, as on the docs site, where the level-1 heading has an id too: after
  `# Setup`, a `## Setup` gets `setup-1`."
  [lines :- [:sequential :string]]
  (loop [[line & more] lines, index 0, in-code? false, seen {}, acc []]
    (if (nil? line)
      acc
      (let [fence? (re-find #"^\s*(```|~~~)" line)
            match  (when-not (or in-code? fence?) (re-matches heading-re line))]
        (if-let [[_ hashes heading explicit] match]
          (let [level  (count hashes)
                text   (heading-text heading)
                base   (or explicit (auto-anchor text))
                n      (get seen base 0)
                anchor (if (zero? n) base (str base "-" n))]
            (recur more (inc index) in-code? (assoc seen base (inc n))
                   (conj acc {:line index, :level level, :heading text, :anchor anchor})))
          (recur more (inc index) (if fence? (not in-code?) in-code?) seen acc))))))

;;; ------------------------------------------------ Index ------------------------------------------------

(def ^:private stop-words
  #{"the" "and" "for" "how" "what" "why" "can" "does" "with" "this" "that" "are" "not" "you" "metabase" "from"
    "when" "where" "which" "into" "your" "our" "get" "use" "using" "its" "it" "is" "do" "to" "in" "of" "on" "an"
    "or" "my" "be" "if" "by" "at" "as" "we"})

(defn- stem
  "The stem of `word` ([[stemmer/stem]]), so that `syncing` matches `sync`. A word with a digit or `_`, such as
  `MB_DB_TYPE` or `h2`, stays as it is."
  [word]
  (if (re-matches #"[a-z]+" word) (stemmer/stem word) word))

(defn- tokens
  "The stems ([[stem]]) of the words of `text` that a search matches: letters, digits and `_`, two characters or more,
  no stop words. `_` stays in a word, so `MB_DB_TYPE` is one token. Each part of such a word is a token too, so that
  `site url` matches `MB_SITE_URL`."
  [text]
  (into []
        (comp (mapcat #(if (str/includes? % "_") (cons % (str/split % #"_")) [%]))
              (remove #(< (count %) 2))
              (remove stop-words)
              ;; Each section of the index keeps its own token counts, so a shared String for each stem saves
              ;; memory.
              (map #(.intern ^String (stem %))))
        (str/split (u/lower-case-en (or text "")) #"[^a-z0-9_]+")))

(defn- page-url-path
  "The path of a page on the docs site: `questions/start.md` gives `questions/start.html`, and `README.md` gives the
  folder."
  [path]
  (if (str/ends-with? path "README.md")
    (subs path 0 (- (count path) (count "README.md")))
    (str/replace path #"\.md$" ".html")))

(defn- docs-version-tag
  "The docs site's version folder for this instance: `v1.64.3` gives `v0.64`, and so does `v1.64.0-beta-SNAPSHOT`. A
  tag whose whole suffix is `-SNAPSHOT` (in any case), such as `v1.64.0-SNAPSHOT`, or a tag that does not hold `v0.` or
  `v1.` and a major version, gives `latest`."
  []
  ;; The same rule as `getDocsUrlForVersion` of the frontend, so that both link to the same folder.
  (if-let [[_ major suffix] (some->> (:tag config/mb-version-info) (re-find #"v[01]\.(\d+)(?:\.\d+)?(-.*)?"))]
    (if (= "-snapshot" (some-> suffix u/lower-case-en))
      "latest"
      (str "v0." major))
    "latest"))

(mu/defn doc-url :- :string
  "The metabase.com URL of a doc page, or of one section of it when `anchor` is not nil, for the version of this
  instance."
  [path   :- :string
   anchor :- [:maybe :string]]
  (str "https://www.metabase.com/docs/" (docs-version-tag) "/" (page-url-path path)
       (when anchor (str "#" anchor))))

(defn- page-sections
  "The sections of a page with `lines`, `heads` from [[headings]] and `page-keys`, a map of the keys that each section
  of the page shares. The first section is the text before the first heading of level 2 or more, with no anchor."
  [lines heads page-keys]
  (let [starts (into [{:line 0, :level 1}] (filter #(< 1 (:level %))) heads)
        ends   (concat (map :line (rest starts)) [(count lines)])]
    (mapv (fn [i {:keys [line level heading anchor]} end]
            (assoc page-keys
                   :heading        heading
                   :anchor         anchor
                   :start          line
                   :end            end
                   :outer-end      (or (:line (m/find-first #(<= (:level %) level) (subvec starts (inc i))))
                                       (count lines))
                   :freqs          (frequencies (mapcat tokens (subvec lines line end)))
                   :heading-tokens (set (tokens heading))))
          (range) starts ends)))

(defn- reference-definitions
  "`{label [index line]}` for each reference definition of `lines`, such as `[sync]: databases/sync.md`. The label is
  in lower case, because a reference matches its definition without regard to case."
  [lines]
  (into {}
        (keep-indexed (fn [index line]
                        (when-let [[_ label] (re-find #"^\[([^\]\n]+)\]:[ \t]*\S" line)]
                          [(u/lower-case-en label) [index line]])))
        lines))

(defn- parse-page
  "The page at `path` as `{:title :lines :refs :h1-anchor :sections}`. `files` are all the doc files, for the
  `include_file` tags. The title is `title` when given, else the frontmatter title, else the level-1 heading, else
  `path`. `:refs` holds the reference definitions of the page ([[reference-definitions]]), and
  `:h1-anchor` the anchor of its level-1 heading, which names the top of the page.

  Each section has these keys:
  - `:path`, `:title`, `:heading` and `:anchor`.
  - `:start`: the index of its first line.
  - `:end`: the index after its last line: the start of the next section, or the end of the page.
  - `:outer-end`: the index after its last subsection: the line of the next heading with the same or a smaller level
    number (`##` for a `###` section), or the end of the page.
  - `:freqs`: the counts of its tokens.
  - `:title-tokens`, `:path-tokens` and `:heading-tokens`: the token sets that [[section-score]] reads."
  [files path text title]
  (let [[frontmatter body] (yaml/split-frontmatter text)
        lines (str/split-lines (root-links path (compact-table-rows (render-liquid files path body))))
        heads (headings lines)
        h1    (m/find-first #(= 1 (:level %)) heads)
        title (or title
                  (frontmatter-title path frontmatter)
                  (:heading h1)
                  path)]
    {:title     title
     :lines     lines
     :refs      (reference-definitions lines)
     :h1-anchor (:anchor h1)
     :sections  (page-sections lines heads {:path         path
                                            :title        title
                                            :title-tokens (set (tokens title))
                                            :path-tokens  (set (tokens path))})}))

(defn- sdk-type-page
  "`[page-path title]` for the snippet of an SDK type: the docs site has a page `embedding/sdk/api/X.html` (TypeDoc
  HTML) for the snippet `embedding/sdk/api/snippets/X.md`, and the snippets of the SDK link to it as
  `embedding/sdk/api/X.md`. Nil for another path."
  [path]
  (when-let [[_ type-name] (re-matches #"embedding/sdk/api/snippets/([^/]+)\.md" path)]
    [(str "embedding/sdk/api/" type-name ".md") type-name]))

(defn- included-paths
  "The paths of the Markdown files that the `include_file` tags of `files` name."
  [files]
  (into #{}
        (mapcat (fn [[path text]]
                  (keep (fn [[_ attributes]] (included-path path attributes))
                        (re-seq include-file-re text))))
        files))

(defn- index-pages
  "The index of the pages in `files`, a map of `{relative-path text}`: `{path page}`, with each page from
  [[parse-page]]. The snippets are not pages, except the snippet of an SDK type ([[sdk-type-page]]), which `read_doc`
  reads by its page path. The search skips a page with `:link-only? true`: an SDK type that another page includes, and
  the list of all the SDK types."
  [files]
  (let [included (included-paths files)]
    (into {}
          (keep (fn [[path text]]
                  (if-let [[type-path type-name] (sdk-type-page path)]
                    ;; The search finds an included type in the page that includes it, next to the text that explains
                    ;; it. The list (`index`) has a heading for each type, so it would be a hit for each type name.
                    [type-path (assoc (parse-page files type-path text type-name)
                                      :link-only? (or (contains? included path) (= "index" type-name)))]
                    (when-not (snippet-path? path)
                      [path (parse-page files path text nil)]))))
          files)))

(defn- load-index []
  (let [index (index-pages (read-files))]
    (if (empty? index)
      (log/warn (str "The doctor found no doc pages, so it cannot search the docs. The EE uberjar has them, and a run "
                     "from source reads the docs/ folder of the working directory."))
      (log/infof "The doctor indexed %d doc pages" (count index)))
    index))

;; The index of the docs: `{path page}`. The pages are immutable, so stopping it does nothing.
(def ^:private docs-component
  (system/mutable-component-handle ::docs (constantly nil)))

(defn- docs-index []
  (system/ensure-started! docs-component load-index (constantly nil)))

(mu/defn available? :- :boolean
  "True when this instance has doc pages to search."
  []
  (boolean (seq (docs-index))))

;;; ------------------------------------------------ Search ------------------------------------------------

(def ^:private max-hits
  "How many sections a search returns."
  8)

(def ^:private max-hits-per-page
  "How many sections of one page a search returns, so that one long page does not fill all the hits."
  2)

(defn- section-score
  "How well `section` matches the stemmed query `terms`. Nil when no term is in its text, its heading, its page title
  or its page path. A term in the page title or the heading counts more than a term in the text, and each matched
  term counts more than repeats of one term."
  [{:keys [freqs title-tokens heading-tokens path-tokens]} terms]
  (let [term-scores (for [term terms
                          :let [n     (get freqs term 0)
                                score (+ (min n 10)
                                         (if (title-tokens term) 10 0)
                                         (if (heading-tokens term) 10 0)
                                         (if (path-tokens term) 5 0))]
                          :when (pos? score)]
                      score)]
    (when (seq term-scores)
      (+ (reduce + term-scores) (* 15 (count term-scores))))))

(def ^:private max-snippet-length
  "The longest match line of a search hit."
  200)

(defn- first-match-index
  "The index in `line` of the first word whose token ([[tokens]]) is in the set `terms`, or nil."
  [line terms]
  (let [matcher (re-matcher #"[A-Za-z0-9_]+" line)]
    (loop []
      (when (.find matcher)
        (if (some terms (tokens (.group matcher)))
          (.start matcher)
          (recur))))))

(defn- snippet
  "The first line of `section` that holds one of the stems `terms`, in at most [[max-snippet-length]] characters, or
  nil. A long line starts up to 60 characters before its first match, with `…` in front, so that the match is in it."
  [{:keys [lines]} {:keys [start end freqs]} terms]
  (when-let [terms (some->> (filter freqs terms) seq set)]
    (some (fn [line]
            (let [line (str/trim line)]
              (when-let [index (and (not (re-find #"^(#|```)" line))
                                    (some terms (tokens line))
                                    (first-match-index line terms))]
                (if (or (<= (count line) max-snippet-length) (< index 60))
                  (u/truncate line max-snippet-length)
                  (str "…" (u/truncate (subs line (- index 60)) (dec max-snippet-length)))))))
          (subvec lines start end))))

(mr/def ::search-hit
  "A hit of [[search]]: a section as `path#anchor`, with its page title, its heading, the URL to cite and a matching
  line. `:anchor` and `:heading` are nil for the text before the first heading of the page."
  [:map {:closed true}
   [:path    :string]
   [:anchor  [:maybe :string]]
   [:title   :string]
   [:heading [:maybe :string]]
   [:url     :string]
   [:snippet [:maybe :string]]])

(defn- top-sections
  "The first [[max-hits]] of `sections`, with at most [[max-hits-per-page]] of one page."
  [sections]
  (:hits (reduce (fn [{:keys [hits per-page] :as acc} {:keys [path] :as section}]
                   (cond
                     (= max-hits (count hits))                    (reduced acc)
                     (<= max-hits-per-page (get per-page path 0)) acc
                     :else                                        {:hits     (conj hits section)
                                                                   :per-page (update per-page path (fnil inc 0))}))
                 {:hits [], :per-page {}}
                 sections)))

(mu/defn search :- [:maybe [:sequential ::search-hit]]
  "The sections that best match `query`, best first, at most [[max-hits]] and at most [[max-hits-per-page]] of one page.
  Empty when the query has no words to match."
  [query :- :string]
  (let [terms (distinct (tokens query))
        pages (docs-index)]
    (when (seq terms)
      (->> (vals pages)
           (remove :link-only?)
           (mapcat :sections)
           (keep #(some->> (section-score % terms) (assoc % :score)))
           (sort-by (juxt (comp - :score) :path :start))
           top-sections
           (mapv (fn [{:keys [path anchor title heading] :as section}]
                   {:path    path
                    :anchor  anchor
                    :title   title
                    :heading heading
                    :url     (doc-url path anchor)
                    :snippet (snippet (get pages path) section terms)}))))))

;;; ------------------------------------------------ Read ------------------------------------------------

(defn- decode-anchor
  "`anchor` with its percent-encoded characters decoded, as in a copied URL: `s%C3%A3o` gives `são`. `anchor` as it is
  when it is not valid percent-encoding."
  [anchor]
  (try
    (URLDecoder/decode (str/replace anchor "+" "%2B") StandardCharsets/UTF_8)
    (catch IllegalArgumentException _
      anchor)))

(mu/defn- normalize-path :- [:tuple [:maybe :string] [:maybe :string]]
  "`[path anchor]` of a page reference such as `docs/questions/start.md#filters`, `/questions/start.html`,
  `questions/start`, a docs site path such as `/docs/latest/questions/start.html`, or a metabase.com docs URL of any
  version, also with a query string such as `?utm_source=product`. The anchor is nil when there is none. The path is
  nil for a reference with only an anchor, such as `#filters`, because it does not name its page."
  [reference :- :string]
  ;; Each step removes one optional part, so a reference with any mix of the parts gives the same path.
  (let [reference     (str/trim reference)
        [path anchor] (str/split reference #"#" 2)
        anchor        (some-> anchor not-empty decode-anchor)
        path          (-> path
                          (str/replace #"\?.*\z" "")
                          (str/replace #"^https?://" "")
                          (str/replace #"^(www\.)?metabase\.com(?=/|\z)" "")
                          (str/replace #"^/+" "")
                          (str/replace #"^docs(/|\z)" "")
                          (str/replace #"^(latest|v\d+\.\d+)(/|\z)" "")
                          (str/replace #"\.html$" ".md"))]
    [(cond
       (and anchor (str/starts-with? reference "#"))   nil
       (or (str/blank? path) (str/ends-with? path "/")) (str path "README.md")
       (str/ends-with? path ".md")                      path
       :else                                            (str path ".md"))
     anchor]))

(defn- used-definitions
  "The lines of the definitions of `refs` ([[reference-definitions]]) that `text` uses, in the order of their first
  use, without the definitions of the lines from `start` to `end`, which `text` holds."
  [refs text start end]
  (->> (re-seq #"\]\[([^\]\n]+)\]|\[([^\]\n]+)\](?:\[\])?(?![(\[:])" text)
       (keep (fn [[_ full-label label]]
               (get refs (u/lower-case-en (or full-label label)))))
       distinct
       (remove (fn [[index]] (<= start index (dec end))))
       (map second)))

(defn- section-text
  "The text of `section` with its subsections. The plans blockquotes of the sections that hold it come first, because a
  plan requirement at the top of a page applies to each of its sections. The text before the first heading holds each
  section. The definitions of the reference links that the section uses come last, also when they are at the end of
  the page."
  [{:keys [lines refs sections]} {:keys [start outer-end]}]
  (let [plans       (for [holder sections
                          :when  (< (:start holder) start (:outer-end holder))
                          line   (subvec lines (:start holder) (:end holder))
                          :when  (plans-line? line)]
                      (str/trimr line))
        body        (subvec lines start outer-end)
        definitions (used-definitions refs (str/join "\n" body) start outer-end)]
    (str/join "\n" (concat plans
                           (when (seq plans) [""])
                           body
                           (when (seq definitions) [""])
                           definitions))))

(defn- html-anchor-section
  "The section with an anchor whose own lines hold the HTML anchor `<a id=\"anchor\">`, as the rows of the SDK props
  tables have, or nil."
  [{:keys [lines sections]} anchor]
  (let [anchor-re (re-pattern (str "<a\\s+(?:id|name)=\"" (Pattern/quote anchor) "\""))]
    (when-let [index (u/index-of #(re-find anchor-re %) lines)]
      (m/find-first #(and (:anchor %) (<= (:start %) index) (< index (:end %))) sections))))

(mr/def ::doc
  "The result of [[read-doc]]: the page or section text (nil when the page has no such anchor), the URL to cite and the
  `[anchor heading]` of each section of the page."
  [:map {:closed true}
   [:path     :string]
   [:title    :string]
   [:anchor   [:maybe :string]]
   [:url      :string]
   [:text     [:maybe :string]]
   [:sections [:sequential [:tuple :string :string]]]])

(mu/defn read-doc :- [:maybe ::doc]
  "A page, or one of its sections when `reference` has an anchor (`path#anchor`). An SDK type such as
  `embedding/sdk/api/MetabaseQuestion.md` is a page too ([[index-pages]]). The anchor of the level-1 heading gives the
  whole page, and an HTML anchor (`<a id=\"x\">`) gives the section that holds it ([[html-anchor-section]]). The text
  of a section starts with the plans blockquotes of the sections that hold it ([[section-text]]). `:sections` lists
  the `[anchor heading]` of each section of the page that has an anchor, so not the text before the first heading.
  `:text` is nil when the page has no such anchor. `:url` holds the anchor only when the page has it. Returns nil when
  there is no such page."
  [reference :- :string]
  (let [[path anchor] (normalize-path reference)]
    (when-let [{:keys [title lines sections h1-anchor] :as page} (some->> path (get (docs-index)))]
      (let [section (when anchor
                      (or (m/find-first #(= anchor (:anchor %)) sections)
                          (html-anchor-section page anchor)))
            whole?  (or (nil? anchor) (= anchor h1-anchor))]
        {:path     path
         :title    title
         :anchor   anchor
         :url      (doc-url path (when (or section whole?) anchor))
         :text     (cond
                     section (section-text page section)
                     whole?  (str/join "\n" lines)
                     :else   nil)
         :sections (u/keepv #(when (:anchor %) [(:anchor %) (:heading %)]) sections)}))))
