(ns dev.find-usages.index
  "The index that [[dev.find-usages]] reads: which var or keyword clj-kondo's parser sees at which position, and
  what the call around it does with it."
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

(defn analysis
  "clj-kondo's analysis of the source under `paths` in `dir`, with file names relative to `dir` and without the items
  that a macro makes, which have no position. `config-dir` is where the config is."
  [dir config-dir paths]
  (let [root     (str (.getPath (io/file dir)) File/separator)
        relative #(cond-> % (str/starts-with? (:filename %) root) (update :filename subs (count root)))
        lint     (into [] (comp (map #(io/file dir %)) (filter #(.exists ^File %)) (map str)) paths)
        ;; the config names hooks that it does not have, which kondo warns of
        found    (binding [*err* (Writer/nullWriter)]
                   (clj-kondo/run! {:lint       lint
                                    :config-dir (io/file config-dir)
                                    :cache      false
                                    :parallel   true
                                    :config     {:analysis {:keywords true, :protocol-impls true, :symbols true}}}))]
    (update-vals (:analysis found) #(into [] (comp (filter :row) (map relative)) %))))

(defn var-name
  "The full name of the var in an item of the analysis that has it under `:ns` and `:name`."
  [{var-ns :ns, simple-name :name}]
  (str var-ns "/" simple-name))

;;;; Items

(defn- position ^long [row col]
  (+ (* 1000000 (long row)) (long col)))

(defn- item
  "The usage or keyword `found` in the analysis, with the full name of its `:var` or its `:kw`. One that is called spans
  the whole call. What a macro hook makes out of a form has the position of that form, and is no `:call?`."
  [{:keys [row col end-row end-col name-row name-col to from from-var reg filename lang defmethod] :as found}]
  (let [line (or name-row row)]
    {:file    filename
     :lang    lang
     :ns      (str (or from (:ns found)))
     :row     row
     :end-row (or end-row row)
     :start   (position row col)
     :end     (position (or end-row row) (or end-col col))
     :line    line
     :call?   (boolean (and to name-col (not= [row col] [line name-col])))
     :var     (when to (str to "/" (:name found)))
     :kw      (when-not to (str ":" (when (:ns found) (str (:ns found) "/")) (:name found)))
     :from    (when from-var (str from "/" from-var))
     :reg     (some-> reg str)
     :method? (boolean defmethod)}))

(defn- nested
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

;;;; Kinds of use

(def ^:private method-macros
  #{"clojure.core/defmethod" "methodical.core/defmethod" "metabase.util.malli/defmethod"})

(def ^:private schema-macros
  #{"metabase.util.malli.registry/def" "metabase.legacy-mbql.schemas.macros/defclause"
    "metabase.legacy-mbql.schemas.macros/defclause*" "metabase.lib.schema.mbql-clause/define-mbql-clause"})

(defn publish?
  "Whether the var named `v` publishes an event. The methods that handle one are methods of it."
  [v]
  (boolean (re-find #"^metabase\.events\.(core|impl)/publish-event!$" v)))

(defn- derive? [v]
  (boolean (re-find #"/derive!?$" v)))

(defn- toucan-kind
  "What a call of the var named `v` does to a model, or nil when it is no Toucan call that takes one."
  [v]
  (when (re-find #"^(toucan2|metabase\.app-db)\." v)
    (condp re-find (last (str/split v #"/" 2))
      #"^(with-|do-)"                                                  nil
      #"^(define-|deftransforms)"                                      :hook
      #"!$"                                                            :write
      #"select|query|count|exists|sum|reducible|table-name|primary-key" :read
      nil)))

(defn- multimethod?
  "Whether the item is the multimethod that the call around it defines a method of."
  [{v :var, :keys [first? method? calls]}]
  (boolean (and v (or method? (and first? (method-macros (:var (first calls))))))))

(defn- hydration-kind
  "The kind of a keyword with no namespace, which only matters as a key that is hydrated."
  [call multimethod kw]
  (when (and call (not= kw ":default"))
    (cond
      (re-find #"^toucan2\..*hydrat" (str multimethod))                                [:define call]
      (re-find #"^metabase\.models\.interface/define-.*hydration-method$" (:var call)) [:define call]
      (re-find #"^toucan2\.(core|hydrate)/hydrate$" (:var call))                       [:hydrate call])))

(defn- model-kind
  "The kind of a model, or of a trait of models, that no macro dispatches on."
  [[call :as calls]]
  (let [[kind by] (some #(when-let [kind (toucan-kind (:var %))] [kind %]) calls)]
    ;; a model that the body of a hook mentions is not the one that it is a hook of
    (if (or (nil? kind) (and (= kind :hook) (not= by call)))
      [:other nil]
      [kind by])))

(defn- keyword-kind
  "The kind of a keyword item and the call that makes it one, or nil when it names nothing that is indexed.
  `multimethods` are those of the file, by the start of the `defmethod` call."
  [multimethods registered {:keys [kw reg] [call :as calls] :calls}]
  (let [multimethod (multimethods (:start call))
        derived?    (and call (or (derive? (:var call)) (= "clojure.core/doto" (:var call))))
        model?      (re-find #"^:(model|hook)/" kw)
        event?      (str/starts-with? kw ":event/")]
    (cond
      (schema-macros reg)                                    [:define call]
      (not (str/includes? kw "/"))                           (hydration-kind call multimethod kw)
      (and (registered kw) (not model?) (not event?))        [:use nil]
      multimethod                                            [(if (publish? multimethod) :handle :method) call]
      derived?                                               [:derive call]
      model?                                                 (model-kind calls)
      event?                                                 (if-let [by (some #(when (publish? (:var %)) %) calls)]
                                                               [:publish by]
                                                               [:other nil]))))

(defn items
  "The items that the analysis `found` in one file, outside of `comment` forms. Each has the `:calls` around it, the
  innermost first, the `:kind` of use that it is, if any, and the call that it is one `:by`. `registered` are the names
  of the schemas."
  [registered found]
  (let [nested-items (remove #(= "clojure.core/comment" (:var (last (:calls %)))) (nested (map item found)))
        multimethods (into {} (comp (filter multimethod?) (map (juxt (comp :start first :calls) :var))) nested-items)]
    (for [{v :var, :as item} nested-items
          :let [[kind by] (cond
                            (multimethod? item) [:method (first (:calls item))]
                            v                   [:use nil]
                            :else               (keyword-kind multimethods registered item))]]
      (assoc item :kind kind :by by))))

;;;; Derivations

(defn multimap
  "The map from each key of the `[k v]` `pairs` to the vector of its distinct values."
  [pairs]
  (update-vals (reduce (fn [m [k v]] (update m k (fnil conj #{}) v)) {} pairs) vec))

(defn closure
  "The names that `links` lead to from `start`, with `start`."
  [links start]
  (loop [seen #{start}, todo [start]]
    (if-let [found (seq (remove seen (mapcat links todo)))]
      (recur (into seen found) (distinct found))
      seen)))

(defn- lifecycle-event?
  "Whether the var named `v` makes a lifecycle event, whose topic derives `:metabase/lifecycle-event` when it is
  published."
  [v]
  (boolean (re-find #"^metabase\.events\.(core|publish)/(create|update|delete|touch)-event$" v)))

(defn- derived-children
  "The keywords that the `derive` call gives the parent `b`, or the parent `a` when it is inside a `doto`. `args` are
  the keywords by the start of the call that takes them. A child that is computed is taken to be any of the `events`
  that the same top-level form names, or else that the file names."
  [args events {:keys [calls start] v :var} [a b]]
  (let [top    (:start (last calls) start)
        object (some #(when (= "clojure.core/doto" (:var %)) %) calls)]
    (cond
      b                                        [a]
      object                                   (take 1 (args (:start object)))
      (str/starts-with? v "metabase.events.") (into []
                                                    (comp (map :kw) (distinct))
                                                    (or (seq (filter #(= top (:start (last (:calls %)))) events))
                                                        events)))))

(defn derivations
  "The `[parent child]` keywords that the `items` of one file derive. A child with no namespace is left out, since it
  could be taken for a hydration key."
  [items]
  (let [keywords (filter :kw items)
        events   (filter #(str/starts-with? (:kw %) ":event/") keywords)
        args     (update-vals (group-by (comp :start first :calls) keywords) #(map :kw (sort-by :start %)))]
    (concat
     (for [{v :var, :keys [start] :as item} items
           :when                            (and v (derive? v))
           :let                             [[a b :as parents] (args start)]
           :when                            a
           child                            (derived-children args events item parents)
           :when                            (str/includes? child "/")]
       [(or b a) child])
     (for [{v :var, :keys [calls]} items
           :when                   (and v (lifecycle-event? v))
           :let                    [published (some #(when (publish? (:var %)) (:start %)) calls)]
           :when                   published
           event                   events
           :when                   (some #(= published (:start %)) (:calls event))]
       [":metabase/lifecycle-event" (:kw event)]))))

;;;; Files

(def ^:private re-export-macros
  #{"potemkin/import-fn" "potemkin/import-macro" "potemkin/import-def" "potemkin/import-vars"
    "metabase.util.namespaces/import-fns" "metabase.util.namespaces/import-fn" "metabase.util.namespaces/import-def"})

(defn- renamed
  "The name that a re-export in `line` gives the var `simple-name`: the second in `(import-fn ns/a b)` or `[a b]`."
  [line simple-name]
  (let [quoted (Pattern/quote simple-name)]
    (or (second (re-find (re-pattern (str "(?:/|\\[)" quoted "\\s+([^\\s()\\[\\]]+)[)\\]]")) line))
        simple-name)))

(defn- vars-around
  "A function from a position to the vars among the `definitions` of one file whose definition it is in."
  [definitions]
  (let [spans (for [{:keys [row col end-row end-col] :as definition} definitions]
                [(position row col) (position (or end-row row) (or end-col col)) (var-name definition)])]
    (memoize (fn [at]
               (into []
                     (comp (filter (fn [[start end]] (<= (long start) (long at) (long end)))) (map peek) (distinct))
                     spans)))))

(defn- top-level-form
  "The top-level form that the item is in, whose code is in `lines`."
  [around lines {:keys [file calls from start row]}]
  (let [top (last calls)]
    {:file  file
     :names (if from [from] (around start))
     :label (str/trim (nth lines (dec (long (or (:row top) row))) ""))
     :macro (:var top)}))

(defn- file-index
  "What one file adds to the parts of the [[index]], from its `items`, its `definitions` and its `lines`."
  [items definitions lines]
  (let [around     (vars-around definitions)
        form       #(top-level-form around lines %)
        re-export? #(re-export-macros (:var (last (:calls %))))
        ours?      #(or (:kw %) (str/starts-with? (:var %) "metabase"))
        named      (into #{} (comp (filter #(= :publish (:kind %))) (map (comp :start :by))) items)]
    {:uses     (for [{:keys [kind line kw] v :var :as item} items
                     :when (and kind (ours? item) (not (re-export? item)))]
                 [(or kw v) [(form item) line kind]])
     :exports  (for [{v :var, :keys [row] :as item} items
                     :when (and v (re-export? item) (not= "potemkin/import-vars" (:var (last (:calls item)))))]
                 [v (str (:ns item) "/" (renamed (nth lines (dec (long row)) "") (last (str/split v #"/" 2))))])
     :derived  (derivations items)
     :computed (for [{v :var, :keys [kind call? start line] :as item} items
                     :when (and v (publish? v) (= kind :use) call? (not (named start)))]
                 [(form item) line])}))

(defn- unparsed-uses
  "The uses that are no items: the implementations of protocols, and the symbols that are quoted."
  [{:keys [var-definitions protocol-impls symbols]}]
  (let [around (update-vals (group-by :filename var-definitions) vars-around)
        form   (fn [{:keys [filename row col from impl-ns]}]
                 {:file  filename
                  :names ((around filename (constantly [])) (position row col))
                  :label (str (or impl-ns from))
                  :macro nil})]
    (concat (for [{:keys [protocol-ns protocol-name method-name row] :as implementation} protocol-impls
                  used [protocol-name method-name]]
              [(str protocol-ns "/" used) [(form implementation) row :implement]])
            (for [{:keys [row] :as quoted} symbols]
              [(str (:symbol quoted)) [(form quoted) row :quoted]]))))

(defn- number-forms
  "The index with each form replaced by its place in a vector of them, under `:forms`."
  [{:keys [uses computed] :as found}]
  (let [forms  (into [] (comp cat (map first) (distinct)) (conj (vals uses) computed))
        number (zipmap forms (range))]
    (assoc found
           :forms    forms
           :uses     (update-vals uses (partial mapv #(update % 0 number)))
           :computed (mapv #(update % 0 number) computed))))

(defn index
  "The index of the source in `dir`, a map of:

  - `:forms`, the top-level forms, as maps of `:file`, the vars it defines as `:names`, its first line as `:label`, and
    the `:macro` it calls
  - `:uses`, from the full name of a var or a keyword to its `[form line kind]` uses, `form` being a place in `:forms`
  - `:exports`, from a var to the names it is re-exported under
  - `:derived`, from a keyword to the ones that derive from it
  - `:computed`, the `[form line]` places that publish an event whose topic is not written there"
  [dir]
  (let [{:keys [var-definitions var-usages keywords] :as found} (analysis dir (io/file dir ".clj-kondo") source-paths)
        registered  (into #{} (comp (filter (comp schema-macros str :reg)) (map (comp :kw item))) keywords)
        definitions (group-by :filename var-definitions)
        files       (pmap (fn [[[file] in-file]]
                            (let [lines (str/split-lines (slurp (io/file dir file)))]
                              (update-vals (file-index (items registered in-file) (definitions file) lines) doall)))
                          (group-by (juxt :filename :lang) (concat var-usages keywords)))
        all         (fn [part] (mapcat part files))]
    (number-forms
     {:uses     (multimap (concat (all :uses)
                                  (filter #(str/starts-with? (first %) "metabase") (unparsed-uses found))))
      :exports  (multimap (concat (all :exports)
                                  (for [{:keys [imported-ns] :as definition} var-definitions :when imported-ns]
                                    [(var-name (assoc definition :ns imported-ns)) (var-name definition)])))
      :derived  (multimap (all :derived))
      :computed (distinct (all :computed))})))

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
  "Writes the [[index]] of the source in `:dir`, as it is now, to [[index-path]]."
  [{:keys [dir], :or {dir "."}}]
  (let [file    (io/file dir index-path)
        source  (fingerprint dir)
        written (assoc (index dir) :source source)
        scratch (File/createTempFile "usages" ".tmp" (doto (.getParentFile (.getAbsoluteFile file)) .mkdirs))]
    (with-open [out (io/output-stream scratch)]
      (transit/write (transit/writer out :msgpack) written))
    (.renameTo scratch file)
    (println "Wrote" index-path)))

(defn written-index
  "The index that [[write!]] left in `dir`. Throws when there is none, and warns when the source has changed since."
  [dir]
  (let [file (io/file dir index-path)]
    (when-not (.exists file)
      (throw (ex-info (str "There is no " index-path ". Run ./bin/mage index-usages first.") {})))
    (let [written (with-open [in (io/input-stream file)]
                    (transit/read (transit/reader in :msgpack)))]
      (when (not= (:source written) (fingerprint dir))
        (binding [*out* *err*]
          (println "The source has changed since the index was written. Run ./bin/mage index-usages to update it.")))
      written)))
