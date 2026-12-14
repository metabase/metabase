(ns dev.find-usages.index
  "What clj-kondo's parser knows of the backend, arranged for [[dev.find-usages]] to read.

  [[write!]] makes the index and writes it to [[index-path]], and [[read!]] only reads that file. Nothing else makes an
  index. Run the first with `./bin/mage index-usages`.

  Everything here comes from clj-kondo's analysis: which var or keyword is at which position, and the span of each
  call. Nothing is found by searching text."
  (:require
   [clj-kondo.core :as clj-kondo]
   [clojure.java.io :as io]
   [clojure.java.shell :as sh]
   [clojure.string :as str]
   [cognitect.transit :as transit])
  (:import
   (java.io File Writer)
   (java.security MessageDigest)
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

;;;; Analysis

(def ^:private source-paths
  ["src" "enterprise/backend/src" "modules/drivers" "test" "enterprise/backend/test" "dev" "bin" "mage"])

(defn- source-files [dir]
  (let [{:keys [exit out err]} (apply sh/sh "git" "-C" (str dir)
                                      "ls-files" "--cached" "--others" "--exclude-standard" "--" source-paths)]
    (when-not (zero? exit)
      (throw (ex-info (str "git ls-files failed: " err) {:dir dir})))
    (into []
          (comp (distinct)
                (filter #(re-find #"\.(clj|cljc|cljs)$" %))
                (filter #(.isFile (io/file dir %))))
          (str/split-lines out))))

(defn analyze
  "clj-kondo's analysis of the source under `paths` in `dir`, with file names relative to `dir` and without the items that
  a macro makes, which have no position. `config-dir` is where the config is. Its warnings are left out, since the config
  names hooks that it does not have."
  [dir config-dir paths]
  (let [root     (str (.getPath (io/file dir)) File/separator)
        relative #(cond-> % (str/starts-with? (:filename %) root) (update :filename subs (count root)))]
    (update-vals (binding [*err* (Writer/nullWriter)]
                   (:analysis
                    (clj-kondo/run! {:lint       (into [] (comp (map #(io/file dir %)) (filter #(.exists ^File %)) (map str)) paths)
                                     :config-dir (io/file config-dir)
                                     :cache      false
                                     :parallel   true
                                     :config     {:analysis {:keywords true, :protocol-impls true, :symbols true}}})))
                 #(into [] (comp (filter :row) (map relative)) %))))

(defn- position ^long [row col]
  (+ (* 1000000 (long row)) (long col)))

(defn item
  "The usage or keyword `found` as a map with its `:start` and `:end` positions, those of the whole call for a call. What a
  macro hook makes out of a form has the position of that form, and is no `:call?`."
  [{:keys [row col end-row end-col name-row name-col to from-var reg filename lang] item-ns :ns, item-name :name, :as found}]
  (let [start (position row col)]
    {:file     filename
     :lang     lang
     :start    start
     :end      (if end-row (position end-row end-col) start)
     :line     (or name-row row)
     :row      row
     :call?    (boolean (and to name-col (not= [row col] [(or name-row row) name-col])))
     :var      (when to (str to "/" item-name))
     :kw       (when-not to (if item-ns (str item-ns "/" item-name) (str item-name)))
     :from     (when from-var (str (:from found) "/" from-var))
     :ns       (str (:from found))
     :reg      (some-> reg str)
     :method?  (boolean (:defmethod found))}))

(defn nest
  "The `items` of one file, each with the `:calls` it is inside of, the innermost first, and whether it is the `:first?`
  item in the innermost."
  [items]
  (loop [[{:keys [start] :as item} & more] (sort-by (juxt :start (comp - :end)) items)
         open   ()
         filled #{}
         acc    (transient [])]
    (if-not item
      (persistent! acc)
      (let [open (drop-while #(< (long (:end %)) (long start)) open)
            call (first open)]
        (recur more
               (cond->> open (:call? item) (cons item))
               (cond-> filled (and call (not= start (:start call))) (conj (:start call)))
               (conj! acc (assoc item :calls (doall open) :first? (not (filled (:start call))))))))))

;;;; Meaning

(def method-macros
  "The macros that define a method of a multimethod."
  #{"clojure.core/defmethod" "methodical.core/defmethod" "metabase.util.malli/defmethod"})

(def ^:private re-export-macros
  #{"potemkin/import-fn" "potemkin/import-macro" "potemkin/import-def" "metabase.util.namespaces/import-fns"
    "metabase.util.namespaces/import-fn" "metabase.util.namespaces/import-def"})

(def schema-macros
  "The macros that register a Malli schema."
  #{"metabase.util.malli.registry/def" "metabase.legacy-mbql.schemas.macros/defclause"
    "metabase.legacy-mbql.schemas.macros/defclause*" "metabase.lib.schema.mbql-clause/define-mbql-clause"})

(defn publish?
  "Whether the item publishes an event, or is a method that handles one."
  [{v :var}]
  (and v (re-find #"^metabase\.events\.(core|impl)/publish-event!$" v)))

(defn toucan-kind
  "What a call of the var `v` does to the rows of a model, or nil when it is no Toucan call that takes one."
  [v]
  (when (re-find #"^(toucan2|metabase\.app-db)\." v)
    (condp re-find (last (str/split v #"/" 2))
      #"^(with-|do-)"                                                  nil
      #"^(define-|deftransforms)"                                      :hook
      #"!$"                                                            :write
      #"select|query|count|exists|sum|reducible|table-name|primary-key" :read
      nil)))

(defn hydration-key
  "The name of the hydration key that a keyword item is, as `hydrate/can_write`: an argument of a call that hydrates it, or
  of one that defines how. `method-starts` are the starts of the `defmethod` calls that do."
  [method-starts {:keys [kw] [call] :calls}]
  (when (and kw
             (not (str/includes? kw "/"))
             (not= kw "default")
             (or (contains? method-starts (:start call))
                 (re-find #"^(toucan2\.(core|hydrate)/hydrate|metabase\.models\.interface/define-.*hydration-method)$"
                          (str (:var call)))))
    (str "hydrate/" kw)))

(defn hydration-method-starts
  "The starts of the `defmethod` calls among the nested `items` of a file that define how a key is hydrated."
  [items]
  (into #{}
        (for [{v :var, :keys [first?] [call] :calls} items
              :when (and v first? (method-macros (:var call)) (re-find #"^toucan2\..*hydrat" v))]
          (:start call))))

(defn- lifecycle-builder?
  "Whether the item makes a lifecycle event, whose topic derives `:metabase/lifecycle-event` when it is published."
  [{v :var}]
  (and v (re-find #"^metabase\.events\.(core|publish)/(create|update|delete|touch)-event$" v)))

(defn- derive-call? [{v :var}]
  (and v (re-find #"/derive!?$" v)))

(defn- event? [kw]
  (and kw (str/starts-with? kw "event/")))

(defn multimap
  "The map from each key of the `[k v]` `pairs` to the vector of its distinct values."
  [pairs]
  (update-vals (reduce (fn [m [k v]] (update m k (fnil conj #{}) v)) {} pairs) vec))

(defn- renamed
  "The name that a re-export in `line` gives the var named `var-name`: the second in `(import-fn ns/a b)` or `[a b]`."
  [line var-name]
  (let [quoted (Pattern/quote var-name)]
    (or (second (re-find (re-pattern (str "(?:/|\\[)" quoted "\\s+([^\\s()\\[\\]]+)[)\\]]")) line))
        var-name)))

(defn derivations
  "The `[parent child]` keywords that the `items` of one file derive. A child that is computed is taken to be any event
  that the same top-level form names, or else that the file names."
  [items]
  (let [keywords (filter :kw items)
        events   (filter (comp event? :kw) keywords)
        args     (group-by (comp :start first :calls) keywords)]
    (concat
     (for [call   (filter derive-call? items)
           :let   [[a b] (map :kw (sort-by :start (args (:start call))))
                   top    (:start (or (last (:calls call)) call))
                   object (first (filter #(= "clojure.core/doto" (:var %)) (:calls call)))]
           :when  a
           child  (cond
                    b                        [a]
                    object                   (take 1 (map :kw (sort-by :start (args (:start object)))))
                    (str/starts-with? (:var call) "metabase.events.")
                    (distinct (map :kw (or (seq (filter #(= top (:start (last (:calls %)))) events)) events))))]
       [(or b a) child])
     (for [builder (filter lifecycle-builder? items)
           :let    [call (first (filter publish? (:calls builder)))]
           :when   call
           event   events
           :when   (some #(= (:start call) (:start %)) (:calls event))]
       ["metabase/lifecycle-event" (:kw event)]))))

(defn- vars-around
  "A function from a position to the vars among the `definitions` of one file whose definition it is in."
  [definitions]
  (let [spans (for [{:keys [row col end-row end-col] :as definition} definitions]
                [(position row col) (position (or end-row row) (or end-col col)) (str (:ns definition) "/" (:name definition))])]
    (memoize (fn [at]
               (into [] (comp (filter (fn [[from to]] (<= (long from) (long at) (long to)))) (map peek) (distinct)) spans)))))

(defn- file-facts
  "The uses, keywords, re-exports and derivations in one file, from its nested `items`, its `definitions` and its `lines`."
  [items definitions lines registered]
  (let [file     (:file (first items))
        around   (vars-around definitions)
        line     #(str/trim (nth lines (dec (long %)) ""))
        form     (fn [{:keys [calls from start row]}]
                   (let [{top-row :row, top-var :var} (last calls)]
                     {:file  file
                      :names (if from [from] (around start))
                      :label (line (or top-row row))
                      :macro top-var}))
        hydrates (hydration-method-starts items)
        linking? (fn [{[call] :calls}]
                   (or (derive-call? call) (method-macros (:var call)) (= "clojure.core/doto" (:var call))))]
    {:uses     (for [{v :var, :keys [calls first? method? line] :as item} items
                     :when (and v
                                (str/starts-with? v "metabase")
                                (not (re-export-macros (:var (last calls))))
                                (not (#{"potemkin/import-vars" "clojure.core/comment"} (:var (last calls)))))]
                 [v [(form item) line (if (or method? (and first? (method-macros (:var (first calls))))) :method :use)]])
     :keywords (for [{:keys [kw calls line reg] :as item} items
                     :let [hydration (hydration-key hydrates item)]
                     :when (and kw
                                (not= "clojure.core/comment" (:var (last calls)))
                                (or hydration (re-find #"^(model|event|hook)/" kw) (registered kw) (linking? item)))]
                 [(or hydration kw) {:form     (form item)
                                     :line     line
                                     :calls    (mapv :var calls)
                                     :defines? (or (contains? schema-macros reg)
                                                   (boolean (and hydration (not (str/ends-with? (:var (first calls)) "/hydrate")))))}])
     :exports  (for [{v :var, :keys [calls row] item-ns :ns} items
                     :when (and v (re-export-macros (:var (last calls))))]
                 [v (str item-ns "/" (renamed (line row) (last (str/split v #"/" 2))))])
     :derived  (derivations items)
     :computed (for [{:keys [calls method?] :as item} items
                     :when (and (publish? item)
                                (not method?)
                                (not (method-macros (:var (first calls))))
                                (:call? item)
                                (not-any? #(and (event? (:kw %)) (some (fn [call] (= (:start item) (:start call))) (:calls %)))
                                          items))]
                 [(form item) (:line item)])}))

(defn- number-forms
  "The `index` with each form replaced by its place in a vector of them, under `:forms`."
  [{:keys [uses keywords computed] :as index}]
  (let [forms (into [] (distinct) (concat (map first (mapcat val uses))
                                          (map :form (mapcat val keywords))
                                          (map first computed)))
        id    (zipmap forms (range))]
    (assoc index
           :forms    forms
           :uses     (update-vals uses (partial mapv #(update % 0 id)))
           :keywords (update-vals keywords (partial mapv #(update % :form id)))
           :computed (mapv #(update % 0 id) computed))))

(defn- build
  "The index of the source in `dir`, a map of:

  - `:forms`, the top-level forms, as maps of `:file`, the vars it defines as `:names`, its first line as `:label`, and
    the `:macro` it calls
  - `:defined`, from a var to its `[file line]` places
  - `:uses`, from a var to its `[form line kind]` uses, a kind being `:use`, `:method`, `:implement` or `:quoted`
  - `:exports`, from a var to the names it is re-exported under
  - `:keywords`, from a model, event, hook or schema keyword, or a hydration key as `hydrate/can_write`, to its uses, as
    maps of `:form`, `:line`, the vars of the `:calls` around it from the innermost, and whether it `:defines?` a schema
    or how to hydrate the key there
  - `:derived`, from a keyword to the ones that derive from it
  - `:computed`, the `[form line]` places that publish an event whose topic is not written there"
  [dir]
  (let [{:keys [var-definitions var-usages keywords protocol-impls symbols]}
        (analyze dir (io/file dir ".clj-kondo") source-paths)

        metabase?   #(str/starts-with? (str %) "metabase")
        registered  (into #{} (comp (map item) (filter (comp schema-macros :reg)) (map :kw)) keywords)
        defined-in  (group-by :filename var-definitions)
        by-file     (group-by (juxt :file :lang) (map item (concat var-usages keywords)))
        facts       (doall (pmap (fn [[[file] items]]
                                   (update-vals (file-facts (nest items) (defined-in file)
                                                            (str/split-lines (slurp (io/file dir file))) registered)
                                                doall))
                                 by-file))
        around      (update-vals defined-in vars-around)
        at          (fn [{:keys [filename row col] :as found} kind]
                      [{:file  filename
                        :names (if-let [vars-at (around filename)] (vars-at (position row col)) [])
                        :label (str (or (:impl-ns found) (:from found)))
                        :macro nil}
                       row kind])]
    (number-forms
     {:defined    (multimap (for [{:keys [filename row imported-ns] :as definition} var-definitions
                                  :when (and (metabase? (:ns definition)) (not imported-ns))]
                              [(str (:ns definition) "/" (:name definition)) [filename row]]))
      :uses       (multimap (concat (mapcat :uses facts)
                                    (for [{:keys [protocol-ns protocol-name method-name] :as impl} protocol-impls
                                          :when (metabase? protocol-ns)
                                          used  [protocol-name method-name]]
                                      [(str protocol-ns "/" used) (at impl :implement)])
                                    (for [{:keys [symbol] :as quoted} symbols
                                          :when (metabase? symbol)]
                                      [(str symbol) (at quoted :quoted)])))
      :exports    (multimap (concat (mapcat :exports facts)
                                    (for [{:keys [imported-ns] :as definition} var-definitions :when imported-ns]
                                      [(str imported-ns "/" (:name definition)) (str (:ns definition) "/" (:name definition))])))
      :keywords   (multimap (mapcat :keywords facts))
      :derived    (multimap (mapcat :derived facts))
      :computed   (into [] (comp (mapcat :computed) (distinct)) facts)})))

;;;; File

(def index-path
  "Where the index is, in the checkout that it is of."
  "target/usages.index")

(defn- fingerprint
  "A hash of the source in `dir` and of this namespace."
  [dir]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (.update digest (.getBytes ^String (slurp (io/resource "dev/find_usages/index.clj"))))
    (doseq [^String file (source-files dir)]
      (.update digest (.getBytes file))
      (.update digest (.getBytes ^String (slurp (io/file dir file)))))
    (apply str (map #(format "%02x" %) (.digest digest)))))

(defn write!
  "Makes the index of the source in `:dir`, as it is now, and writes it in place of the one that is there."
  [{:keys [dir], :or {dir "."}}]
  (let [file    (io/file dir index-path)
        source  (fingerprint dir)
        index   (assoc (build dir) :source source)
        partial (File/createTempFile "usages" ".tmp" (doto (.getParentFile (.getAbsoluteFile file)) .mkdirs))]
    (with-open [out (io/output-stream partial)]
      (transit/write (transit/writer out :msgpack) index))
    (.renameTo partial file)
    (println "Wrote" index-path)))

(defn read!
  "The index that [[write!]] left in `dir`. Fails when there is none, and warns when the source has changed since."
  [dir]
  (let [file (io/file dir index-path)]
    (when-not (.exists file)
      (throw (ex-info (str "There is no " index-path ". Run ./bin/mage index-usages first.") {})))
    (let [index (with-open [in (io/input-stream file)]
                  (transit/read (transit/reader in :msgpack)))]
      (when (not= (:source index) (fingerprint dir))
        (binding [*out* *err*]
          (println "The source has changed since the index was written. Run ./bin/mage index-usages to update it.")))
      index)))
