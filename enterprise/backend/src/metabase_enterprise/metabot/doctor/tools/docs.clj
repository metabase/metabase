(ns metabase-enterprise.metabot.doctor.tools.docs
  "The doctor tools that read the Metabase docs of this instance's version: `search_docs` and `read_doc`. Their outputs
  hold no instance data: only the text of the public docs, their metabase.com URLs, fixed messages, and the query or
  path that the model gave."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.metabot.doctor.docs :as doctor.docs]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.metabot.util :as metabot.u]
   [metabase.util.quoting :as quoting]))

(def ^:private no-docs
  "The docs are not available on this instance.")

(def ^:private max-read-length
  "The longest output of one `read_doc` call, for all its paths together: their texts, headers, notes and section
  lists. For a longer page, the model reads a section."
  40000)

(def ^:private max-read-paths
  "How many paths one `read_doc` call takes."
  3)

(def ^:private path-arg
  "The schema of one path of `read_doc`, in its single and its batched form."
  [:string {:min 1, :description "For example troubleshooting-guide/sync-fingerprint-scan.md#syncing"}])

(def ^:private max-queries
  "How many queries one `search_docs` call takes."
  5)

(def ^:private max-hits-per-query
  "How many hits each query of a `search_docs` call with more than one query returns. A call with one query returns
  all the hits of [[doctor.docs/search]]."
  5)

(def ^:private query-arg
  "The schema of one query of `search_docs`, in its single and its batched form."
  [:string {:min 1, :description "A few keywords for one topic"}])

(defn- hit-ref [{:keys [path anchor]}]
  (str path (when anchor (str "#" anchor))))

(defn- hit-text [{:keys [title heading snippet] :as hit}]
  (str "- " (hit-ref hit) ": " title (when heading (str " > " heading))
       (when snippet (str "\n  match: " snippet))))

(def ^:private hits-header
  (str "Sections that match, best first. Read the one that fits the question with read_doc and its path#anchor. "
       "A hit with no #anchor matched the text before the first heading of its page: read_doc reads the whole page "
       "for it."))

(defn- query-block
  "The hits of one query. A hit whose path#anchor is in `listed`, because an earlier query of the call listed it, shows
  only its path#anchor."
  [query hits listed]
  (str "Query \"" query "\":\n"
       (if (seq hits)
         (str/join "\n" (for [hit hits]
                          (if (listed (hit-ref hit))
                            (str "- " (hit-ref hit) " (listed above)")
                            (hit-text hit))))
         "No section matched. Try fewer or other keywords.")))

(defn- queries-text
  "The output of a `search_docs` call from `entries`, the entries of its queries in order (see
  [[tools/BatchedTool]]). Each entry holds the hits of its query as `:structured-output`. A call with more than one
  query shows at most [[max-hits-per-query]] hits for each query."
  [entries]
  ;; No entry has `:failed?`: `handle` throws no declared recoverable error, and another error fails the whole call.
  (let [max-hits (if (next entries) max-hits-per-query Long/MAX_VALUE)]
    (loop [[{:keys [item structured-output]} & more] entries, listed #{}, blocks []]
      (if (nil? item)
        (str hits-header "\n\n" (str/join "\n\n" blocks))
        (let [hits (take max-hits structured-output)]
          (recur more (into listed (map hit-ref) hits) (conj blocks (query-block (:query item) hits listed))))))))

(defn- sections-text
  "The list of `sections`, the `[anchor heading]` pairs of a page, in at most `max-length` characters. When the list is
  longer, it ends with the count of the sections that it leaves out."
  [sections max-length]
  (let [header "Sections of this page (read one with path#anchor):"
        lines  (mapv (fn [[anchor heading]] (str "\n- " anchor ": " heading)) sections)
        shown  (if (<= (reduce + (count header) (map count lines)) max-length)
                 lines
                 ;; Room for the line that counts the sections that the list leaves out.
                 (let [room (- max-length (count header) 80)]
                   (loop [[line & more] lines, length 0, shown []]
                     (if (and line (<= (+ length (count line)) room))
                       (recur more (+ length (count line)) (conj shown line))
                       shown))))
        hidden (- (count lines) (count shown))]
    (str header (str/join shown)
         (when (pos? hidden)
           (str "\n(" hidden " more sections are not listed: search for the one that you need.)")))))

(defn- cut-note
  "The note after a text cut at `length`. `shared?` is true when the cut comes from the length limit that the paths of
  one call share, and the text fits when its path is read alone."
  [anchor length shared?]
  (cond
    shared? (str "\n\n[The " (if anchor (str "section #" anchor) "page") " is cut here, at " length " characters, "
                 "because the paths of this call share the length limit. Read this path alone to get all of it.]\n")
    anchor  (str "\n\n[The section #" anchor " is cut here, at " length " characters. The text after this point "
                 "cannot be read. Its subsections that have an anchor can be read one at a time.]\n")
    :else   (str "\n\n[The page is cut here, at " length " characters.]\n")))

(defn- doc-text
  "The output for `doc`, the result of [[doctor.docs/read-doc]], in at most `max-length` characters. `alone-length` is
  the most that its path gets when it is read alone. A text that does not fit is cut, and a note and the list of the
  page's sections follow it. The list of a cut text takes at most half of `max-length`, and the list for a missing
  section at most half of `alone-length`."
  [{:keys [title url text anchor sections] :as doc} max-length alone-length]
  (if (nil? text)
    (let [message (str "The page \"" title "\" (" (:path doc) ") has no section #" anchor ".\n")]
      (str message (sections-text sections (min (- max-length (count message)) (quot alone-length 2)))))
    (let [header (str "Page: " title "\nURL to cite: " url "\n\n")
          full   (+ (count header) (count text))]
      (if (<= full max-length)
        (str header text)
        (let [shared? (<= full alone-length)
              listed  (sections-text sections (quot max-length 2))
              ;; The note for `max-length` is at least as long as the note for the shorter length of the cut.
              length  (max 0 (- max-length (count header) (count listed)
                                (count (cut-note anchor max-length shared?))))]
          (str header (subs text 0 length) (cut-note anchor length shared?) listed))))))

(defn- entry-text
  "The output of one path of a `read_doc` call, from its `entry` (see [[tools/BatchedTool]]): the rendered error of a
  path that failed, which is short and is not cut, or the text of its doc ([[doc-text]])."
  [{:keys [failed? output structured-output]} max-length alone-length]
  (if failed?
    output
    (doc-text structured-output max-length alone-length)))

(defn- doc-element [path body]
  (str "<doc path=\"" (llm-shape/escape-xml path) "\">\n" body "\n</doc>"))

(defn- docs-text
  "The output of a `read_doc` call from `entries`, the entries of its paths in order (see [[tools/BatchedTool]]): each
  path in a `<doc>` element. Each entry that did not fail holds its doc as `:structured-output`. The whole output fits
  in [[max-read-length]]: a path whose output is shorter than an equal part gets all of it, and the longer ones share
  the rest ([[metabot.u/fair-shares]])."
  [entries]
  (let [paths    (mapv (comp :path :item) entries)
        wrappers (mapv #(count (doc-element % "")) paths)
        alone    (mapv #(- max-read-length %) wrappers)
        overhead (+ (reduce + wrappers) (* (count "\n\n") (dec (count entries))))
        lengths  (mapv #(count (entry-text %1 Long/MAX_VALUE %2)) entries alone)
        shares   (metabot.u/fair-shares lengths (- max-read-length overhead))]
    (str/join "\n\n" (map (fn [path entry share alone-length]
                            (doc-element path (entry-text entry share alone-length)))
                          paths entries shares alone))))

(tools/defrecoverable doc-not-found!
  "No doc page has the path that `read_doc` was given."
  {:payload     [:map {:closed true} [:path :string]]
   :status-code 404
   :quoted      {:path quoting/quoted}}
  [{:keys [path]}]
  {:message  (str "No doc page at " (quoting/quoted path) ".")
   :recovery [{:uses #{"search_docs"}
               :text "Use a path that `search_docs`, a skill or a link in a page that you read gave."}]})

(defn- distinct-trimmed-items
  "The batched items of `xs`, the queries or paths of one call: `{k x}` for each `x` trimmed, without repeats, in order."
  [k xs]
  (into [] (comp (map str/trim) (distinct) (map (fn [x] {k x}))) xs))

(defn- item-output
  "The result of `handle`, with `text` as its output. It does not redact `text`: [[tools/call]] runs these tools only
  through [[tools/run-batched]], and `compose` makes the output of the call from the docs of its entries, not from
  this text. So `compose` alone gives its output through [[doctor.common/tool-output]], and a call reads the secrets
  of the instance once, not once for each query or path."
  [text]
  {:output text})

(defrecord SearchDocsTool []
  tools/Tool
  (declaration [_]
    {:name        "search_docs"
     :description (str "Search the Metabase docs of this instance's version with a few specific keywords. Returns "
                       "the best sections, each as path#anchor with its page title, heading and a matching line. "
                       "Then read the best section with read_doc.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true} [:query query-arg]]})

  (handle [_ {:keys [query]} _ctx]
    (if (doctor.docs/available?)
      (let [hits (doctor.docs/search query)]
        ;; `compose` reads the hits of each query, to cut them and to mark the hits that an earlier query listed.
        (assoc (item-output (queries-text [{:item {:query query}, :structured-output hits}]))
               :structured-output hits))
      (item-output no-docs)))

  tools/BatchedTool
  (batched-declaration [_ declared]
    (assoc declared
           :description (str "Search the Metabase docs of this instance's version. Give one query for each topic, a "
                             "few specific keywords each, for example [\"ldap group sync\", \"saml group mapping\"]. "
                             "Put all the searches that you need now in one call. Returns the best sections of each "
                             "query, each as path#anchor with its page title, heading and a matching line. Then read "
                             "the best section with read_doc.")
           :args        [:map {:closed true}
                         [:queries [:sequential {:min 1, :max max-queries} query-arg]]]))

  (batched-args [_ {:keys [queries]}]
    (distinct-trimmed-items :query queries))

  (compose [_ entries _ctx]
    ;; The availability is the same for each query, so the call says once that the docs are not available.
    (doctor.common/tool-output (if (doctor.docs/available?) (queries-text entries) no-docs))))

(def search-docs-tool
  "`search_docs`: one query through [[tools/handle]], several through [[tools/run-batched]]."
  (->SearchDocsTool))

(defrecord ReadDocTool []
  tools/Tool
  (declaration [_]
    {:name        "read_doc"
     :description (str "Read a page of the Metabase docs of this instance's version, or one section of it. Pass a "
                       "docs path as search_docs, a skill or a link in a page that you read gives it, or a "
                       "metabase.com docs URL: with #anchor for one section (faster, and usually enough), without it "
                       "for the whole page. Returns the text and the URL to cite.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true} [:path path-arg]]})

  (handle [_ {:keys [path]} _ctx]
    (if (doctor.docs/available?)
      (if-let [doc (doctor.docs/read-doc path)]
        ;; `docs-text` reads the doc of each path, to share the length limit of the call among them.
        (assoc (item-output (doc-text doc max-read-length max-read-length)) :structured-output doc)
        (doc-not-found! {:path path}))
      (item-output no-docs)))

  tools/BatchedTool
  (batched-declaration [_ declared]
    (assoc declared
           :description (str "Read pages of the Metabase docs of this instance's version, or sections of them. Pass "
                             "up to " max-read-paths " docs paths as search_docs, a skill or a link in a page that you "
                             "read gives them, or metabase.com docs URLs: with #anchor for one section (faster, and "
                             "usually enough), without it for the whole page. Put all the reads that you need now in "
                             "one call. Returns the text of each path and the URL to cite. The paths of "
                             "one call share a limit of " max-read-length " characters.")
           :args        [:map {:closed true}
                         [:paths [:sequential {:min 1, :max max-read-paths} path-arg]]]))

  (batched-args [_ {:keys [paths]}]
    (distinct-trimmed-items :path paths))

  (compose [_ entries _ctx]
    ;; The availability is the same for each path, so the call says once that the docs are not available.
    (doctor.common/tool-output (if (doctor.docs/available?) (docs-text entries) no-docs))))

(def read-doc-tool
  "`read_doc`: one path through [[tools/handle]], several through [[tools/run-batched]]."
  (->ReadDocTool))
