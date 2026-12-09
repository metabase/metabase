(ns metabase-enterprise.metabot.doctor.tools.docs
  "The doctor tools that read the Metabase docs of this instance's version: `search_docs` and `read_doc`. Their outputs
  hold no instance data: only the text of the public docs, their metabase.com URLs, fixed messages, and the query or
  path that the model gave."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.metabot.doctor.docs :as doctor.docs]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.metabot.tools.core :as tools]))

(def ^:private no-docs
  "The docs are not available on this instance.")

(def ^:private max-read-length
  "The longest text that one `read_doc` call returns, for all its paths together. For a longer page, the model reads a
  section."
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

(defn- sections-text [sections]
  (str "Sections of this page (read one with path#anchor):\n"
       (str/join "\n" (for [[anchor heading] sections] (str "- " anchor ": " heading)))))

(defn- cut-text
  "`text` cut at `max-length`, with a note that says whether the cut text is a section (`anchor` is not nil) or the
  whole page."
  [text max-length anchor sections]
  (str (subs text 0 max-length)
       (if anchor
         (str "\n\n[The section #" anchor " is cut here, at " max-length " characters. The text after this point "
              "cannot be read. Its subsections that have an anchor can be read one at a time.]\n")
         (str "\n\n[The page is cut here, at " max-length " characters.]\n"))
       (sections-text sections)))

(defn- doc-text
  "The text of `doc`, the result of [[doctor.docs/read-doc]] for `path`, with its text cut at `max-length`. `doc` is
  nil when there is no such page."
  [path doc max-length]
  (if-let [{:keys [title url text anchor sections]} doc]
    (if (nil? text)
      (str "The page \"" title "\" (" (:path doc) ") has no section #" anchor ".\n" (sections-text sections))
      (str "Page: " title "\nURL to cite: " url "\n\n"
           (if (< max-length (count text))
             (cut-text text max-length anchor sections)
             text)))
    (str "No doc page at \"" path "\". Use a path that search_docs returned.")))

(defn- docs-text
  "The output of a `read_doc` call from `entries`, the entries of its paths in order (see [[tools/BatchedTool]]): each
  path in a `<doc>` element. Each entry holds its doc as `:structured-output`, or none when there is no such page.
  The paths share [[max-read-length]]."
  [entries]
  (let [max-length (quot max-read-length (count entries))]
    (str/join "\n\n" (for [{:keys [item structured-output]} entries
                            :let [path (:path item)]]
                        (str "<doc path=\"" path "\">\n" (doc-text path structured-output max-length) "\n</doc>")))))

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
        ;; `queries-text` reads the hits of each query, to cut them and to mark the hits that an earlier query listed.
        (assoc (doctor.common/tool-output (str hits-header "\n\n" (query-block query hits #{})))
               :structured-output (vec hits)))
      (doctor.common/tool-output no-docs)))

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
    (mapv (fn [query] {:query query}) (distinct (map str/trim queries))))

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
                       "path that search_docs returned: with #anchor for one section (faster, and usually enough), "
                       "without it for the whole page. Returns the text and the URL to cite.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true} [:path path-arg]]})

  (handle [_ {:keys [path]} _ctx]
    (if (doctor.docs/available?)
      (let [doc (doctor.docs/read-doc path)]
        ;; `docs-text` reads the doc of each path, to share the length limit of the call among them.
        (cond-> (doctor.common/tool-output (doc-text path doc max-read-length))
          doc (assoc :structured-output doc)))
      (doctor.common/tool-output no-docs)))

  tools/BatchedTool
  (batched-declaration [_ declared]
    (assoc declared
           :description (str "Read pages of the Metabase docs of this instance's version, or sections of them. Pass "
                             "up to " max-read-paths " paths that search_docs returned: with #anchor for one section "
                             "(faster, and usually enough), without it for the whole page. Put all the reads that you "
                             "need now in one call. Returns the text of each path and the URL to cite. The paths of "
                             "one call share a limit of " max-read-length " characters.")
           :args        [:map {:closed true}
                         [:paths [:sequential {:min 1, :max max-read-paths} path-arg]]]))

  (batched-args [_ {:keys [paths]}]
    (mapv (fn [path] {:path path}) (distinct (map str/trim paths))))

  (compose [_ entries _ctx]
    ;; The availability is the same for each path, so the call says once that the docs are not available.
    (doctor.common/tool-output (if (doctor.docs/available?) (docs-text entries) no-docs))))

(def read-doc-tool
  "`read_doc`: one path through [[tools/handle]], several through [[tools/run-batched]]."
  (->ReadDocTool))
