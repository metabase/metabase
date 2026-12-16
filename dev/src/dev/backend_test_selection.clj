(ns dev.backend-test-selection
  (:require
   [clj-yaml.core :as yaml]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.java.shell :as sh]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.tools.namespace.parse :as ns.parse]
   [clojure.tools.reader :as reader]
   [dev.module-source :as module-source]
   [metabase.util.malli :as mu]
   [rewrite-clj.node :as n]
   [rewrite-clj.parser :as parser])
  (:import
   (java.io BufferedInputStream BufferedOutputStream PushbackReader StringReader)
   (java.nio ByteBuffer)
   (java.nio.charset StandardCharsets)
   (java.nio.file Files)
   (java.security MessageDigest)
   (java.util HexFormat IdentityHashMap)))

(set! *warn-on-reflection* true)

(def ^:private roots ["test" "enterprise/backend/test" ".clj-kondo/test"])
(def ^:private source-path #"(?:test|enterprise/backend/test|\.clj-kondo/test)/.+\.cljc?")
(def ^:private editable-path #"(?:test|enterprise/backend/test)/.+\.cljc?")
(def ^:private revision #"[0-9a-f]{40}")
(def ^:private regular-modes #{"100644" "100755"})
(def ^:private snapshot-config ".github/file-paths.yaml")

(defn- require-evidence [valid? message]
  (when-not valid?
    (throw (ex-info message {}))))

(mu/defn- git :- :string [args :- [:sequential :string]]
  (let [{:keys [exit out err]} (apply sh/sh "git" args)]
    (require-evidence (zero? exit) (format "git %s failed: %s" (first args) err))
    out))

(mu/defn- records :- [:vector :string] [output :- :string]
  (if (empty? output)
    []
    (do
      (require-evidence (str/ends-with? output "\u0000") "Incomplete NUL-delimited Git output")
      (vec (butlast (str/split output #"\u0000" -1))))))

(mu/defn- identity-evidence :- :map [{:keys [repository run-id attempt base tested], :as request} :- :map]
  (require-evidence (and (string? repository) (re-matches #"[^/\s]+/[^/\s]+" repository)
                         (string? run-id) (re-matches #"[1-9][0-9]*" run-id) (= attempt 1)
                         (every? #(and (string? %) (re-matches revision %)) [base tested])
                         (not= base tested))
                    "Missing or invalid selection identity")
  (assoc (select-keys request [:repository :run-id :attempt :base :tested]) :schema 1))

(mu/defn- raw-changes :- [:vector :map] [base :- :string tested :- :string]
  (let [entries (records (git ["diff" "--raw" "-z" "--no-renames" "--no-ext-diff" "--no-abbrev"
                               base tested "--"]))]
    (require-evidence (and (seq entries) (even? (count entries))) "Empty or incomplete Git diff")
    (mapv (fn [[header path]]
            (let [[_ old-mode new-mode old-blob new-blob status]
                  (re-matches #":([0-9]{6}) ([0-9]{6}) ([0-9a-f]{40}) ([0-9a-f]{40}) ([ADM])" header)]
              (require-evidence (and status
                                     (if (= status "A") (= old-mode "000000") (regular-modes old-mode))
                                     (if (= status "D") (= new-mode "000000") (regular-modes new-mode)))
                                (str "Unsupported change: " path))
              {:path path, :status (keyword status)
               :old-blob (when-not (= status "A") old-blob)
               :new-blob (when-not (= status "D") new-blob)}))
          (partition 2 entries))))

(mu/defn- snapshot-matcher [pattern :- :string]
  (cond
    (re-matches #"[\w./-]+/\*\*" pattern)
    (let [prefix (subs pattern 0 (- (count pattern) 2))] #(str/starts-with? % prefix))

    (re-matches #"[\w./-]+" pattern)
    #(= pattern %)

    (re-matches #"[\w./-]+\*[\w.-]+" pattern)
    (let [[prefix suffix] (str/split pattern #"\*")
          glob (re-pattern (str (java.util.regex.Pattern/quote prefix) "[^/]*" (java.util.regex.Pattern/quote suffix)))]
      #(re-matches glob %))

    :else
    (throw (ex-info (str "Unsupported snapshot filter: " pattern) {}))))

(mu/defn- check-eligible-paths [paths :- [:sequential :string] snapshot-patterns :- [:sequential :string]]
  (let [snapshot-matchers (mapv snapshot-matcher snapshot-patterns)]
    (require-evidence (seq paths) "No changed paths")
    (doseq [path paths]
      (require-evidence (re-matches editable-path path) (str "Not a backend test source: " path))
      (require-evidence (not-any? #(% path) snapshot-matchers) (str "Snapshot-sensitive change: " path)))))

(mu/defn- snapshot-patterns :- [:sequential :string] [revision :- :string]
  (let [patterns (:app_db_snapshot (yaml/parse-string (git ["show" (str revision ":" snapshot-config)])
                                                      :max-aliases-for-collections 256
                                                      :allow-duplicate-keys false))]
    (require-evidence (and (sequential? patterns) (seq patterns) (every? string? patterns))
                      "Missing or invalid app_db_snapshot filter")
    patterns))

(mu/defn- inventory :- :map [revision :- :string]
  (let [entries (records (git (into ["ls-tree" "-rz" revision "--"] roots)))
        sources (into []
                      (keep (fn [entry]
                              (let [[header path] (str/split entry #"\t" 2)
                                    [mode kind blob] (str/split header #" ")]
                                (require-evidence path "Incomplete Git tree record")
                                (when (re-matches source-path path)
                                  (require-evidence (and (= kind "blob") (regular-modes mode)
                                                         (re-matches #"[0-9a-f]{40}" blob))
                                                    (str "Unreadable test source: " path))
                                  [path blob]))))
                      entries)
        by-path (into (sorted-map) sources)]
    (require-evidence (and (= (count sources) (count by-path))
                           (every? (fn [root] (some #(str/starts-with? % (str root "/")) (keys by-path))) roots))
                      "Incomplete test source inventory")
    by-path))

(mu/defn- blob-source :- :string [^BufferedInputStream in :- [:fn #(instance? BufferedInputStream %)]
                                  ^BufferedOutputStream out :- [:fn #(instance? BufferedOutputStream %)]
                                  blob :- :string]
  (.write out (.getBytes (str blob "\n") StandardCharsets/UTF_8))
  (.flush out)
  (let [header (loop [acc (StringBuilder.)]
                 (let [b (.read in)]
                   (require-evidence (and (not= b -1) (< (.length acc) 100)) "Invalid git cat-file header")
                   (if (= b (int \newline)) (str acc) (recur (.append acc (char b))))))
        [_ object-id size] (re-matches #"([0-9a-f]{40}) blob ([0-9]+)" header)
        size (some-> size parse-long)]
    (require-evidence (and (= blob object-id) size (<= 0 size Integer/MAX_VALUE)) (str "Missing Git blob: " blob))
    (let [bytes (.readNBytes in (int size))]
      (require-evidence (and (= size (alength bytes)) (= (.read in) (int \newline))) (str "Truncated Git blob: " blob))
      (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap bytes))))))

(mu/defn- read-blobs :- :map [blobs :- [:sequential :string]]
  (let [process (.start (doto (ProcessBuilder. ^"[Ljava.lang.String;" (into-array ["git" "cat-file" "--batch"]))
                          (.redirectError java.lang.ProcessBuilder$Redirect/INHERIT)))]
    (try
      (let [sources (with-open [in (BufferedInputStream. (.getInputStream process))
                                out (BufferedOutputStream. (.getOutputStream process))]
                      (into {} (map (fn [blob] [blob (blob-source in out blob)])) blobs))]
        (require-evidence (zero? (.waitFor process)) "Git could not finish reading test sources")
        sources)
      (finally
        (.destroy process)))))

(mu/defn- declaration [source :- :string]
  (with-open [input (PushbackReader. (StringReader. source))]
    (binding [reader/*read-eval* false
              reader/*data-readers* {}
              reader/*default-data-reader-fn* tagged-literal]
      (ns.parse/read-ns-decl input))))

(mu/defn- checked-changes :- [:vector :map] [changes :- [:vector :map] old-inventory :- :map new-inventory :- :map
                                             sources :- :map]
  (mapv (fn [{:keys [path old-blob new-blob], :as change}]
          (require-evidence (and (= old-blob (old-inventory path)) (= new-blob (new-inventory path)))
                            (str "Diff does not match inventory: " path))
          (let [ns-name-for (fn [blob]
                              (when blob
                                (let [nom (some-> (sources blob) declaration ns.parse/name-from-ns-decl)]
                                  (require-evidence (symbol? nom) (str "Changed file has no namespace: " path))
                                  nom)))]
            (assoc change :old-namespace (ns-name-for old-blob) :new-namespace (ns-name-for new-blob))))
        changes))

(mu/defn- git-inputs :- :map [request :- :map]
  (let [{:keys [base tested], :as identity} (identity-evidence request)
        changes (raw-changes base tested)
        _ (check-eligible-paths (mapv :path changes) (concat (snapshot-patterns base) (snapshot-patterns tested)))
        old-inventory (inventory base)
        new-inventory (inventory tested)
        blobs (read-blobs (distinct (concat (vals old-inventory) (vals new-inventory))))]
    {:identity identity
     :changes (checked-changes changes old-inventory new-inventory blobs)
     :old-inventory old-inventory
     :new-inventory new-inventory
     :sources blobs}))

(mu/defn- forms [node :- [:maybe [:fn n/node?]]]
  (remove #(or (n/printable-only? %) (= :uneval (n/tag %))) (:children node)))

(mu/defn- token [node :- [:maybe [:fn n/node?]]]
  (when (and node (= :token (n/tag node)))
    (n/sexpr node)))

(mu/defn- symbol-token :- [:maybe :symbol] [node :- [:maybe [:fn n/node?]]]
  (let [value (token node)] (when (symbol? value) value)))

(mu/defn- conditional [node :- [:fn n/node?]]
  (when (= :reader-macro (n/tag node))
    (let [[op alternatives] (forms node)]
      (when (contains? #{'? (symbol "?@")} (token op))
        (let [pairs (forms alternatives)]
          (require-evidence (and (= :list (n/tag alternatives)) (even? (count pairs)))
                            (str "Invalid reader conditional: " (n/string node)))
          (let [selected (some (fn [[feature form]]
                                 (when (#{:clj :default} (token feature)) form))
                               (partition 2 pairs))]
            (if (= '? (token op))
              (when selected [selected])
              (forms selected))))))))

(mu/defn- jvm-nodes [node :- [:maybe [:fn n/node?]]]
  (let [nodes (forms node)]
    (mapcat (fn [child]
              (if (and (= :reader-macro (n/tag child))
                       (contains? #{'? (symbol "?@")} (token (first (forms child)))))
                (conditional child)
                [child]))
            nodes)))

(defn- libspecs [prefix spec]
  (let [qualified #(if prefix (symbol (str prefix "." %)) %)]
    (cond
      (symbol? spec) [[(qualified spec) {}]]
      (keyword? spec) []
      (and (sequential? spec) (symbol? (first spec)))
      (let [[nom & opts] spec]
        (if (or (empty? opts) (keyword? (first opts)))
          [[(qualified nom) (apply hash-map opts)]]
          (mapcat #(libspecs (qualified nom) %) opts)))
      :else (throw (ex-info "Unsupported libspec" {:form spec})))))

(mu/defn- imports [spec :- [:or :symbol sequential?]]
  (if (sequential? spec)
    (map #(symbol (str (first spec) "." %)) (rest spec))
    [spec]))

(mu/defn- class-namespace [class-name :- :symbol]
  (when-let [[_ pkg] (re-matches #"(.+)\.[A-Z][^./]*" (str class-name))]
    (symbol (str/replace pkg "_" "-"))))

(mu/defn- without-meta [node :- [:maybe [:fn n/node?]]]
  (if (= :meta (some-> node n/tag))
    (recur (last (jvm-nodes node)))
    node))

(defn- libspec-locations [prefix node]
  (let [node (without-meta node)
        [head & options] (jvm-nodes node)
        nom (or (symbol-token node) (symbol-token head))]
    (when nom
      (let [qualified (if prefix (symbol (str prefix "." nom)) nom)]
        (if (or (empty? options) (keyword? (token (first options))))
          [[qualified (:row (meta node))]]
          (mapcat #(libspec-locations qualified %) options))))))

(defn- static-locations [ns-node]
  (into {}
        (mapcat (fn [clause]
                  (let [[op & specs] (jvm-nodes clause)]
                    (case (token op)
                      (:require :use) (mapcat #(libspec-locations nil %) specs)
                      :import (for [spec specs
                                    :let [spec (without-meta spec)
                                          [package & classes] (jvm-nodes spec)]
                                    [class-name node] (if-let [nom (symbol-token spec)]
                                                        [[nom spec]]
                                                        (for [class classes]
                                                          [(symbol (str (token package) "." (token class))) class]))
                                    :let [nom (class-namespace class-name)]
                                    :when nom]
                                [nom (:row (meta node))])
                      nil))))
        (jvm-nodes ns-node)))

(mu/defn- namespace-context :- :map [decl :- [:maybe sequential?]]
  (let [clauses (filter seq? (drop 2 decl))
        specs   (mapcat (fn [[op & specs]]
                          (when (#{:require :use} op) (mapcat #(libspecs nil %) specs)))
                        clauses)
        imported (mapcat (fn [[op & specs]] (when (= op :import) (mapcat imports specs))) clauses)
        deps (into (ns.parse/deps-from-ns-decl decl) (keep class-namespace) imported)]
    {:namespace (ns.parse/name-from-ns-decl decl)
     :static deps
     :aliases (into {} (keep (fn [[nom opts]] (when-let [a (or (:as opts) (:as-alias opts))] [a nom]))) specs)
     :renames (into {} (mapcat (fn [[nom {:keys [refer rename]}]]
                                 (for [sym (distinct (concat (when (sequential? refer) refer) (keys rename)))]
                                   [(get rename sym sym) (symbol (str nom) (name sym))])))
                    specs)}))

(defn- resolved-symbol [sym {:keys [aliases renames]}]
  (when (symbol? sym)
    (if-let [qualified (namespace sym)]
      (symbol (str (get aliases (symbol qualified) qualified)) (name sym))
      (get renames sym sym))))

(mu/defn- quoted [node :- [:maybe [:fn n/node?]]]
  (when node
    (let [children (jvm-nodes node)]
      (cond
        (#{:quote :syntax-quote} (n/tag node)) (first children)
        (and (= :list (n/tag node)) (#{'quote 'clojure.core/quote} (token (first children)))) (second children)))))

(mu/defn- literal-targets [op :- :symbol args :- [:sequential [:fn n/node?]] context :- :map]
  (let [variant (name op)
        literal (some-> (first args) quoted token)]
    (cond
      (#{"require" "use"} variant)
      (when (every? #(or (keyword? (token %)) (quoted %)) args)
        (into #{} (mapcat (fn [arg] (when-let [value (quoted arg)] (map first (libspecs nil (n/sexpr value)))))) args))

      (and (#{"resolve" "requiring-resolve" "find-var"} variant) (= 1 (count args)) (symbol? literal))
      (if-let [nom (namespace literal)]
        (into #{(symbol nom)} (keep #(some-> % namespace symbol)) [(resolved-symbol literal context)])
        #{(:namespace context)})

      (and (= "ns-resolve" variant) (#{2 3} (count args)) (symbol? literal))
      (when-let [target (some-> (last args) quoted symbol-token)]
        (cond-> #{literal} (namespace target) (conj (symbol (namespace target)))))

      (and (#{"find-ns" "the-ns" "ns-publics" "ns-interns" "ns-map"} variant) (= 1 (count args)) (symbol? literal))
      #{literal})))

(def ^:private core-lookups
  '#{require use resolve requiring-resolve find-var ns-resolve find-ns the-ns ns-publics ns-interns ns-map
     eval load load-file load-string})

(def ^:private dataset-resolver 'metabase.test.data.impl/resolve-dataset-definition)
(def ^:private dataset-definitions 'metabase.test.data.dataset-definitions)
(def ^:private cli-dataset-helpers
  '#{metabase.test.data.impl/drop-dataset! metabase.test.data.impl/test-drop-dataset})

(mu/defn- lookup? [sym :- [:maybe :symbol]]
  (when (symbol? sym)
    (let [nom (namespace sym)]
      (or (and (or (nil? nom) (= "clojure.core" nom)) (core-lookups (symbol (name sym))))
          (= dataset-resolver sym)
          (cli-dataset-helpers sym)
          (#{'metabase.classloader.core/require 'metabase.classloader.impl/require} sym)))))

(defn- classpath-filter [form binding-symbol context]
  (let [[op & args] (when (seq? form) form)
        op (resolved-symbol op context)]
    (cond
      (and (= op 'and) (seq args))
      (let [predicates (mapv #(classpath-filter % binding-symbol context) args)]
        (when (every? some? predicates) #(every? (fn [pred] (pred %)) predicates)))

      (and (= op 'not) (= 1 (count args)))
      (some-> (classpath-filter (first args) binding-symbol context) complement)

      (and (= 2 (count args)) (string? (second args))
           (#{binding-symbol (list 'name binding-symbol)} (first args)))
      (let [value (if (= binding-symbol (first args)) str name)
            literal (second args)]
        (cond
          (= op 'clojure.string/starts-with?) #(str/starts-with? (value %) literal)
          (= op 'clojure.string/ends-with?) #(str/ends-with? (value %) literal)
          (= op 'clojure.string/includes?) #(str/includes? (value %) literal))))))

(defn- classpath-lookup [op children context]
  (when (and (= 'doseq op) (= 3 (count children)))
    (let [[_ binding-node call-node] children
          [call-op call-arg :as call] (when (= :list (n/tag call-node)) (jvm-nodes call-node))]
      (when (and (= 2 (count call))
                 (#{'clojure.core/require 'require 'metabase.classloader.core/require 'metabase.classloader.impl/require}
                  (resolved-symbol (token call-op) context)))
        (let [[binding-symbol source filter-key predicate :as bindings] (n/sexpr binding-node)
              [scan-op scan-arg :as scan] (when (seq? source) source)
              [classpath-op :as classpath] (when (seq? scan-arg) scan-arg)]
          (when (and (symbol? binding-symbol) (= :when filter-key) (= 4 (count bindings))
                     (= 2 (count scan)) (= 'clojure.tools.namespace.find/find-namespaces (resolved-symbol scan-op context))
                     (= 1 (count classpath)) (= 'clojure.java.classpath/system-classpath (resolved-symbol classpath-op context))
                     (= (token call-arg) binding-symbol))
            (classpath-filter predicate binding-symbol context)))))))

(mu/defn- form-op :- [:maybe :symbol] [node :- [:maybe [:fn n/node?]] context :- :map]
  (when (= :list (some-> node n/tag))
    (let [op (resolved-symbol (token (first (jvm-nodes node))) context)]
      (if (= "clojure.core" (some-> op namespace)) (symbol (name op)) op))))

(mu/defn- private-function :- [:maybe :map] [node :- [:fn n/node?] context :- :map]
  (when (and (= :list (n/tag node)) (= 'defn- (form-op node context)))
    (let [[_ nom & tail] (jvm-nodes node)
          [params & body] (drop-while #(or (= :map (n/tag %)) (str/starts-with? (n/string %) "\"")) tail)
          params (without-meta params)]
      (when (= :vector (some-> params n/tag))
        {:name-node nom, :params (mapv (comp token without-meta) (jvm-nodes params)), :result (last body)}))))

(mu/defn- method-key-filter :- [:maybe fn?] [node :- [:maybe [:fn n/node?]] context :- :map]
  (when (= 'into (form-op node context))
    (let [[_ empty-set xf keys-form :as call] (jvm-nodes node)
          [_ predicate :as filter-form] (jvm-nodes xf)
          [_ params guard :as fn-form] (jvm-nodes predicate)
          [_ bindings test-form :as guard-form] (jvm-nodes guard)
          [nom ns-form :as pairs] (jvm-nodes bindings)
          [_ arg :as ns-call] (jvm-nodes ns-form)]
      (when (and (= 4 (count call)) (= 'sorted-set (form-op empty-set context))
                 (= 1 (count (jvm-nodes empty-set)))
                 (= 'filter (form-op xf context)) (= 2 (count filter-form))
                 (= 'fn (form-op predicate context)) (= 3 (count fn-form))
                 (= 'when-let (form-op guard context)) (= 3 (count guard-form)) (= 2 (count pairs))
                 (= 'namespace (form-op ns-form context)) (= 2 (count ns-call))
                 (symbol? (token arg)) (= [(token arg)] (mapv token (jvm-nodes params)))
                 (symbol? (token nom))
                 (= 'keys (form-op keys-form context))
                 (= 'methods (form-op (second (jvm-nodes keys-form)) context)))
        (classpath-filter (n/sexpr test-form) (token nom) context)))))

(mu/defn- source-index :- :map [tree :- [:fn n/node?]]
  (let [nodes (tree-seq #(seq (jvm-nodes %)) jvm-nodes tree)
        index (IdentityHashMap.)]
    (doseq [node nodes, child (jvm-nodes node)] (.put index child node))
    {:nodes nodes, :parent #(.get index %)}))

(mu/defn- private-calls :- [:maybe sequential?] [{:keys [nodes parent]} :- :map
                                                 {:keys [name-node params arities]} :- :map]
  (let [nom (token name-node)
        arities (or arities #{(count params)})
        mentions (remove #(identical? % name-node)
                         (filter #(and (symbol? (token %)) (= (name nom) (name (token %)))) nodes))
        calls (mapv (fn [mention]
                      (let [call (parent mention)
                            parts (vec (jvm-nodes call))]
                        (when (and (= :list (some-> call n/tag)) (identical? mention (first parts))
                                   (= nom (token mention)) (arities (dec (count parts))))
                          call)))
                    mentions)]
    (when (and (seq calls) (every? some? calls)) calls)))

(mu/defn- bounded-namespace-lookup :- [:maybe fn?]
  [{:keys [parent], :as index} :- :map tree :- [:fn n/node?] context :- :map lookup :- [:fn n/node?]]
  (let [parents parent
        functions (into {} (keep (fn [node]
                                   (when-let [f (private-function node context)] [(token (:name-node f)) f])))
                        (jvm-nodes tree))]
    (letfn [(inputs [nom idx seen]
              (when-let [calls (private-calls index (functions nom))]
                (let [bounds (map #(bound (nth (jvm-nodes %) (inc idx)) % :dispatch seen) calls)]
                  (when (every? some? bounds) (mapcat identity bounds)))))
            (local-binding [sym use seen]
              (loop [inner use, outer (parents use)]
                (when outer
                  (let [op (form-op outer context)
                        [_ binding-form & body] (jvm-nodes outer)
                        f (private-function outer context)]
                    (cond
                      f (when-let [idx (first (keep-indexed #(when (= sym %2) %1) (:params f)))]
                          (inputs (token (:name-node f)) idx seen))

                      (and (#{'let 'doseq 'for} op) (some #(identical? inner %) body))
                      (let [bindings (vec (jvm-nodes binding-form))
                            [nom value] bindings]
                        (if (and (= 2 (count bindings)) (= sym (token nom)))
                          (if (= 'let op)
                            (bound value outer :dispatch seen)
                            (let [[producer :as call] (jvm-nodes value)
                                  {:keys [params result]} (functions (token producer))]
                              (when (and (= 1 (count call)) (= [] params))
                                (when-let [pred (method-key-filter result context)] [pred]))))
                          (when (and (even? (count bindings)) (every? #(symbol? (token %)) (take-nth 2 bindings))
                                     (not-any? #(= sym (token %)) (take-nth 2 bindings)))
                            (recur outer (parents outer)))))

                      (#{'defn 'fn 'fn* 'letfn 'loop 'if-let 'when-let 'if-some 'when-some} op) nil
                      :else (recur outer (parents outer)))))))
            (bound [expr use kind seen]
              (when-not (seen (meta expr))
                (let [seen (conj seen (meta expr))
                      [_ arg :as call] (jvm-nodes expr)]
                  (case kind
                    :symbol (when (= :list (n/tag expr))
                              (when (and (= 'symbol (form-op expr context)) (= 2 (count call)))
                                (bound arg use :string seen)))
                    :string (when (and (= 'namespace (form-op expr context)) (= 2 (count call)))
                              (bound arg use :dispatch seen))
                    :dispatch (when (symbol? (token expr)) (local-binding (token expr) use seen))))))]
      (let [arg (second (jvm-nodes lookup))
            preds (if (symbol? (token arg))
                    (loop [outer (parents lookup)]
                      (when outer
                        (if (= 'let (form-op outer context))
                          (let [[_ bindings] (jvm-nodes outer)
                                pairs (partition 2 (jvm-nodes bindings))]
                            (when (every? #(symbol? (token (first %))) pairs)
                              (when-let [value (some (fn [[nom value]] (when (= (token nom) (token arg)) value)) pairs)]
                                (bound value outer :symbol #{}))))
                          (recur (parents outer)))))
                    (when arg (bound arg lookup :symbol #{})))]
        (when (seq preds) (fn [nom] (some #(% nom) preds)))))))

(mu/defn- model-namespace-targets :- [:maybe [:set :symbol]] [source :- :string]
  (let [tree (parser/parse-string-all source)
        decl (declaration source)
        definitions (for [node (jvm-nodes tree)
                          :let [[op nom & body] (jvm-nodes node)]
                          :when (and (= 'def (token op)) (= 'model->namespace (token nom)))]
                      (some-> (last body) quoted n/sexpr))]
    (when (and (= 'metabase.models.resolution (ns.parse/name-from-ns-decl decl)) (= 1 (count definitions)))
      (let [models (first definitions)]
        (when (and (map? models) (seq models) (every? keyword? (keys models)) (every? symbol? (vals models)))
          (set (vals models)))))))

(mu/defn- load-model-targets :- [:maybe [:set :symbol]]
  [{:keys [base tested]} :- :map]
  (when (every? #(and (string? %) (re-matches revision %)) [base tested])
    (let [targets (mapv #(model-namespace-targets (git ["show" (str % ":src/metabase/models/resolution.clj")]))
                        (distinct [base tested]))]
      (when (every? some? targets) (apply set/union targets)))))

(mu/defn- walk-list :- sequential? [node :- [:fn n/node?]]
  (tree-seq #(seq (jvm-nodes %)) jvm-nodes node))

(mu/defn- mentions-binding? :- :boolean [sym :- :symbol binding :- [:fn n/node?]]
  (boolean (some #(= sym (token %)) (walk-list binding))))

(mu/defn- loop-source :- [:maybe [:fn n/node?]]
  [{:keys [parent]} :- :map context :- :map node :- [:fn n/node?] sym :- [:maybe :symbol] binding-match? :- fn?]
  (when (symbol? sym)
    (loop [inner node, outer (parent node)]
      (when outer
        (let [op (form-op outer context)
              [_ bindings & body] (jvm-nodes outer)
              entries (partition 2 (jvm-nodes bindings))]
          (cond
            (#{'for 'doseq} op)
            (let [[[binding source] & clauses] entries]
              (when (and (binding-match? binding)
                         (or (some #(identical? inner %) body)
                             (and (identical? inner bindings)
                                  (some (fn [[_ clause]]
                                          (some #(identical? node %) (walk-list clause)))
                                        clauses)))
                         (every? (fn [[binding init]]
                                   (case (token binding)
                                     (:when :while) true
                                     :let (not-any? (partial mentions-binding? sym) (take-nth 2 (jvm-nodes init)))
                                     (and (not (keyword? (token binding))) (not (mentions-binding? sym binding)))))
                                 clauses))
                source))

            (and (= 'let op) (some #(mentions-binding? sym (first %)) entries)) nil
            (#{'defn 'defn- 'fn 'fn* 'letfn 'loop 'if-let 'when-let 'if-some 'when-some} op) nil
            :else (recur outer (parent outer))))))))

(mu/defn- discovered-namespace? :- :boolean
  [index :- :map context :- :map node :- [:fn n/node?] arg :- [:maybe [:fn n/node?]]]
  (let [nom (symbol-token arg)
        source (loop-source index context node nom #(= nom (token %)))]
    (and (= 'all-ns (form-op source context)) (= 1 (count (jvm-nodes source))))))

(declare ^:private enclosing-let-init)

(mu/defn- driver-extension-load? :- :boolean
  [{:keys [parent], :as index} :- :map context :- :map node :- [:fn n/node?]]
  (let [[_ apply-form local loader] (take-while some? (iterate parent node))
        [_ require-op target options :as application] (jvm-nodes apply-form)
        [_ bindings] (jvm-nodes local)
        [_ expected-ns :as assignments] (jvm-nodes bindings)
        {:keys [params result], :as require-function} (when loader (private-function loader context))]
    (boolean
     (and (#{'metabase.classloader.core/require 'metabase.classloader.impl/require} (resolved-symbol (token require-op) context))
          (identical? node require-op) (= 'apply (form-op apply-form context)) (= 4 (count application))
          (= 'let (form-op local context)) (identical? result local) (= 2 (count assignments))
          (= (token (first assignments)) (token target))
          (= ['driver '& (token options)] params)
          (= '(symbol (or (namespace driver) (str "metabase.test.data." (name driver)))) (some-> expected-ns n/sexpr))
          (when-let [calls (private-calls index (assoc require-function :arities #{1 2}))]
            (when (every? #(= 'driver (token (second (jvm-nodes %)))) calls)
              (let [wrapper (some #(when (= 'defn- (form-op % context)) %)
                                  (take-while some? (iterate parent (first calls))))
                    wrapper-fn (when wrapper (private-function wrapper context))]
                (and (= '[driver] (:params wrapper-fn))
                     (every? (fn [call] (some #(identical? wrapper %) (take-while some? (iterate parent call)))) calls)
                     (when-let [inputs (private-calls index wrapper-fn)]
                       (every?
                        (fn [input]
                          (let [arg (symbol-token (second (jvm-nodes input)))
                                source (loop-source index context input arg #(= arg (token %)))
                                init (enclosing-let-init index context input arg)]
                            (or (and (= 'driver arg) (= 'metabase.driver/the-initialized-driver (form-op init context))
                                     (= '[driver] (mapv token (rest (jvm-nodes init)))))
                                (and (= 'parents (form-op source context))
                                     (= '[metabase.driver/hierarchy driver]
                                        (mapv #(resolved-symbol (token %) context) (rest (jvm-nodes source))))
                                     (some #(identical? wrapper %) (take-while some? (iterate parent input)))))))
                        inputs))))))))))

(mu/defn- registered-driver-target :- [:maybe :keyword]
  [context :- :map node :- [:maybe [:fn n/node?]]]
  (when-let [[_ auto nom] (some->> node n/string (re-matches #":(:?)([^\s]+)"))]
    (let [kw (keyword nom)]
      (if (= ":" auto)
        (when-let [target (if-let [qualifier (namespace kw)]
                            (get-in context [:aliases (symbol qualifier)])
                            (:namespace context))]
          (keyword (str target) (name kw)))
        kw))))

(mu/defn- model-map-lookup :- :boolean
  [index :- :map context :- :map node :- [:fn n/node?] arg :- [:fn n/node?]]
  (let [model-map 'metabase.models.resolution/model->namespace
        source (loop-source index context node (symbol-token arg)
                            (fn [pair] (and (= :vector (some-> pair n/tag))
                                            (= 2 (count (jvm-nodes pair)))
                                            (= (token arg) (token (second (jvm-nodes pair)))))))]
    (or (and (= :list (some-> arg n/tag))
             (= 2 (count (jvm-nodes arg))) (= model-map (form-op arg context)))
        (= model-map (resolved-symbol (token source) context)))))

(mu/defn- enclosing-let-init :- [:maybe [:fn n/node?]]
  [{:keys [parent]} :- :map context :- :map node :- [:fn n/node?] sym :- [:maybe :symbol]]
  (when sym
    (loop [inner node, outer (parent node)]
      (when outer
        (let [op (form-op outer context)
              [_ bindings & body] (jvm-nodes outer)]
          (cond
            (= 'let op)
            (let [entries (partition 2 (jvm-nodes bindings))
                  entries (if (some #(identical? inner %) body)
                            entries
                            (take-while (fn [[_ value]]
                                          (not-any? #(identical? node %) (walk-list value)))
                                        entries))
                  pair (last (filter #(mentions-binding? sym (first %)) entries))]
              (if pair
                (when (= sym (token (first pair))) (second pair))
                (recur outer (parent outer))))
            (#{'defn 'defn- 'fn 'fn* 'letfn 'loop 'if-let 'when-let 'if-some 'when-some 'for 'doseq} op) nil
            :else (recur outer (parent outer))))))))

(mu/defn- local-declaration? :- :boolean [{:keys [parent]} :- :map context :- :map node :- [:fn n/node?]]
  (let [bindings (parent node)
        scope (parent bindings)
        [_ scope-bindings] (jvm-nodes scope)]
    (boolean (and (identical? bindings scope-bindings)
                  (#{'let 'for 'doseq} (form-op scope context))
                  (some #(identical? node %) (take-nth 2 (jvm-nodes bindings)))))))

(mu/defn- dataset-targets :- [:maybe [:set :symbol]]
  [{:keys [parent]} :- :map {:keys [namespace], :as context} :- :map node :- [:fn n/node?] args :- sequential?]
  (let [[scope value] args
        literal-scope (some-> scope quoted symbol-token)
        caller? (or (= namespace literal-scope)
                    (and (= '*ns* (token scope))
                         (not-any? #(#{'binding 'with-bindings 'with-bindings*} (form-op % context))
                                   (take-while some? (iterate parent (parent node))))))
        dataset (some-> value quoted symbol-token)
        qualifier (some-> dataset clojure.core/namespace symbol)]
    (when (and (= 2 (count args)) dataset (or caller? (and literal-scope (not qualifier))))
      (cond-> (set [dataset-definitions (if caller? namespace literal-scope)])
        qualifier (conj qualifier (get-in context [:aliases qualifier] qualifier))))))

(mu/defn- dataset-resolver-body? :- :boolean
  [{:keys [parent]} :- :map {:keys [namespace], :as context} :- :map node :- [:fn n/node?]]
  (and (= 'metabase.test.data.impl namespace)
       (let [[_ ancestor _ top] (take-while some? (iterate parent node))
             definition (if (= 'do (form-op ancestor context)) (parent top) top)
             [_ name-node _ params deref-body] (jvm-nodes definition)
             body (first (jvm-nodes deref-body))
             [_ caller fallback & _] (jvm-nodes body)
             [_ load fixed] (jvm-nodes fallback)]
         (boolean
          (and (= 'defn (form-op definition context)) (= 'resolve-dataset-definition (token name-node))
               (= '[namespace-symb symb] (some-> params n/sexpr)) (= :deref (some-> deref-body n/tag))
               (= 'or (form-op body context)) (or (identical? node caller) (identical? node fixed))
               (= '(ns-resolve namespace-symb symb) (some-> caller n/sexpr))
               (= 'do (form-op fallback context)) (= 3 (count (jvm-nodes fallback)))
               (= 'metabase.classloader.core/require (form-op load context))
               (= dataset-definitions (some-> (second (jvm-nodes load)) quoted symbol-token))
               (= '(ns-resolve 'metabase.test.data.dataset-definitions symb) (some-> fixed n/sexpr)))))))

(mu/defn- dataset-expansion? :- :boolean
  [{:keys [parent]} :- :map {:keys [namespace], :as context} :- :map node :- [:fn n/node?]]
  (boolean
   (and (= 'metabase.test.data namespace)
        (some (fn [outer]
                (and (= 'defmacro (form-op outer context))
                     (= 'dataset (token (second (jvm-nodes outer))))))
              (take-while some? (iterate parent node)))
        (= :syntax-quote (some-> (parent node) n/tag))
        (= '((quote (clojure.core/unquote (ns-name *ns*))) (quote (clojure.core/unquote dataset)))
           (map n/sexpr (rest (jvm-nodes node)))))))

(mu/defn- classpath-collection-lookup :- [:maybe fn?] [index :- :map context :- :map node :- [:fn n/node?]]
  (let [[_ lookup names :as call] (jvm-nodes node)
        lookup (resolved-symbol (token lookup) context)]
    (when (and (= 3 (count call))
               (let [op (form-op node context)]
                 (or (and (= 'apply op) (#{'require 'clojure.core/require 'metabase.classloader.core/require
                                           'metabase.classloader.impl/require} lookup))
                     (and (= 'map op) (#{'ns-publics 'clojure.core/ns-publics 'ns-interns 'clojure.core/ns-interns}
                                       lookup)))))
      (let [source (enclosing-let-init index context node (symbol-token names))
            [_ predicate all-names :as filter-form] (jvm-nodes source)
            scan (when source (enclosing-let-init index context source (symbol-token all-names)))
            [_ classpath :as scan-form] (jvm-nodes scan)]
        (when (and (= 'filter (form-op source context)) (= 3 (count filter-form))
                   (= 'clojure.tools.namespace.find/find-namespaces (form-op scan context)) (= 2 (count scan-form))
                   (= 'clojure.java.classpath/system-classpath (form-op classpath context))
                   (= 1 (count (jvm-nodes classpath)))
                   (#{:fn :list} (n/tag predicate)))
          (let [[fn-op [binding :as params] test-form :as function] (n/sexpr predicate)]
            (when (and (#{'fn 'fn*} fn-op) (vector? params) (= 1 (count params))
                       (symbol? binding) (= 3 (count function)))
              (classpath-filter test-form binding context))))))))

(mu/defn- source-directory-lookup :- [:maybe [:set :string]]
  [tree :- [:fn n/node?] index :- :map context :- :map node :- [:fn n/node?] arg :- [:fn n/node?]]
  (let [source (loop-source index context node (symbol-token arg) #(= (token arg) (token %)))
        producer (token (first (jvm-nodes source)))]
    (when (and (symbol? producer) (= 1 (count (jvm-nodes source))))
      (let [functions (into {} (keep (fn [node]
                                       (when-let [f (private-function node context)] [(token (:name-node f)) f])))
                            (jvm-nodes tree))
            {:keys [params result]} (functions producer)
            [_ key scan-call :as mapping] (jvm-nodes result)
            scan (functions (token (first (jvm-nodes scan-call))))]
        (when (and (= [] params (:params scan)) (= 3 (count mapping))
                   (= 'map (form-op result context)) (= :namespace (token key))
                   (= 1 (count (jvm-nodes scan-call))))
          (let [[_ bindings result :as scan-form] (jvm-nodes (:result scan))
                [dir dir-list _ _ file files _ _ :as clauses] (jvm-nodes bindings)
                file-name (some-> file n/sexpr)
                paths (some-> dir-list n/sexpr)
                [_ file-arg] (jvm-nodes files)
                result-map (some-> result n/sexpr)
                transform (when (map? result-map) (:namespace result-map))
                [thread-op relative [regex-op pattern replacement :as regex-call]
                 [slash-op & slash-args] [underscore-op & underscore-args] convert :as steps]
                (when (seq? transform) transform)]
            (when (and (= 'for (form-op (:result scan) context)) (= 3 (count scan-form))
                       (= 8 (count clauses)) (vector? paths) (seq paths)
                       (every? #{"src" "enterprise/backend/src"} paths)
                       (= [:when :when] (mapv token [(nth clauses 2) (nth clauses 6)]))
                       (= 'file-seq (form-op files context)) (= 2 (count (jvm-nodes files)))
                       (= 'clojure.java.io/file (form-op file-arg context))
                       (= [(token dir)] (mapv token (rest (jvm-nodes file-arg))))
                       (= 6 (count steps)) (= '-> thread-op) (= 'symbol convert)
                       (= relative (list 'subs (list '.getPath file-name) (list 'inc (list 'count (token dir)))))
                       (= 3 (count regex-call)) (= '(re-pattern "\\.clj$") pattern) (= "" replacement)
                       (= ["/" "."] slash-args) (= ["_" "-"] underscore-args)
                       (every? #(= 'clojure.string/replace (resolved-symbol % context)) [regex-op slash-op underscore-op]))
              (set paths))))))))

(mu/defn- production-directory-targets :- [:maybe :map] [{:keys [base tested]} :- :map]
  (when (every? #(and (string? %) (re-matches revision %)) [base tested])
    (into {}
          (for [root ["src" "enterprise/backend/src"]]
            [root (into #{}
                        (comp (filter #(str/ends-with? % ".clj"))
                              (map #(symbol (-> (subs % (inc (count root)))
                                                (str/replace #"\.clj$" "")
                                                (str/replace "/" ".")
                                                (str/replace "_" "-")))))
                        (mapcat #(records (git ["ls-tree" "-rz" "--name-only" % "--" root]))
                                (distinct [base tested])))]))))

(mu/defn- literal-eval-form :- [:maybe [:fn n/node?]] [node :- [:maybe [:fn n/node?]]]
  (when-let [operand (quoted node)]
    (if (= :syntax-quote (n/tag node))
      (letfn [(expand [node]
                (case (n/tag node)
                  :unquote (let [arg (first (jvm-nodes node))
                                 data (when (and arg (not= :syntax-quote (n/tag arg))) (quoted arg))]
                             (when (= :token (some-> data n/tag)) data))
                  (:unquote-splicing :syntax-quote :reader-macro) nil
                  (if (n/inner? node)
                    (let [expanded (mapv expand (:children node))]
                      (when (every? some? expanded) (n/replace-children node expanded)))
                    node)))]
        (expand operand))
      operand)))

(mu/defn- static-eval-forms :- [:maybe sequential?] [{:keys [parent], :as index} :- :map
                                                     context :- :map call :- [:fn n/node?]]
  (let [arg (second (jvm-nodes call))]
    (if-let [form (literal-eval-form arg)]
      [form]
      (when-let [sym (token arg)]
        (loop [outer (parent call)]
          (when outer
            (let [op (form-op outer context)]
              (cond
                (= 'defn- op)
                (when-let [f (private-function outer context)]
                  (when-let [idx (first (keep-indexed #(when (= sym %2) %1) (:params f)))]
                    (when-let [calls (private-calls index f)]
                      (let [forms (mapv #(literal-eval-form (nth (jvm-nodes %) (inc idx))) calls)]
                        (when (every? some? forms) forms)))))

                (#{'defn 'fn 'fn* 'letfn 'loop 'let 'if-let 'when-let 'if-some 'when-some 'for 'doseq} op) nil
                :else (recur (parent outer))))))))))

(mu/defn- fresh-proxy-namespace? :- :boolean
  [tree :- [:fn n/node?] context :- :map initializer :- [:maybe [:fn n/node?]]]
  (let [[head _ :as call] (jvm-nodes initializer)
        factory (symbol-token head)]
    (boolean
     (and (= :list (some-> initializer n/tag)) (= 2 (count call)) factory
          (some (fn [node]
                  (let [{:keys [params result name-node]} (private-function node context)]
                    (when (and (= factory (token name-node)) (= '[metadata] params))
                      (let [[op creation update :as steps] (n/sexpr result)
                            [construct [prefix-generator prefix :as generation] :as constructor] creation]
                        (and (= 3 (count steps)) (= 'doto op)
                             (= 2 (count constructor)) (= 'create-ns construct)
                             (= 2 (count generation)) (= 'gensym prefix-generator) (string? prefix)
                             (= '(alter-meta! merge metadata) update))))))
                (jvm-nodes tree))))))

(mu/defn- generated-proxy-targets :- [:maybe [:set :symbol]]
  [tree :- [:fn n/node?] {:keys [parent], :as index} :- :map context :- :map node :- [:fn n/node?]]
  (let [scope (parent node)
        definition (parent scope)
        {:keys [params result], :as f} (when definition (private-function definition context))
        operand (second (jvm-nodes node))]
    (when (and (= :syntax-quote (some-> operand n/tag)) (= 'binding (form-op scope context))
               (= '[*ns* a-ns] (some-> (second (jvm-nodes scope)) n/sexpr))
               (identical? scope result) (= '[a-ns syms] params))
      (let [[_ _ body :as thunk] (some-> operand quoted n/sexpr)
            [macro-op bindings sentinel :as redef] (when (seq? body) body)]
        (when (and (= '(fn []) (take 2 thunk)) (= 3 (count thunk) (count redef))
                   (= 'metabase.test.util.dynamic-redefs/with-dynamic-fn-redefs (resolved-symbol macro-op context))
                   (nil? sentinel)
                   (= '[(clojure.core/unquote-splicing
                         (mapcat (fn [s] [s '(clojure.core/constantly :redef)]) syms))] bindings))
          (when-let [calls (private-calls index f)]
            (let [targets (for [call calls
                                :let [[_ ns-arg symbols] (jvm-nodes call)
                                      initializer (enclosing-let-init index context call (symbol-token ns-arg))
                                      values (some-> symbols quoted n/sexpr)]]
                            (when (and (some #(#{'deftest 'clojure.test/deftest} (form-op % context))
                                             (take-while some? (iterate parent call)))
                                       (fresh-proxy-namespace? tree context initializer)
                                       (vector? values) (every? symbol? values))
                              values))]
              (when (every? some? targets)
                (into #{} cat targets)))))))))

(mu/defn- private-literal-vector
  [tree :- [:fn n/node?] index :- :map context :- :map name-node :- [:fn n/node?] uses :- sequential?]
  (let [nom (token name-node)
        [definition :as definitions] (for [root (jvm-nodes tree)
                                           :let [[_ defined] (jvm-nodes root)]
                                           :when (and (= 'def (form-op root context))
                                                      (= nom (token (without-meta defined))))]
                                       root)]
    (when (and (symbol? nom) (= 1 (count definitions)))
      (let [[_ var-node & body] (jvm-nodes definition)
            declaration (without-meta var-node)
            [value :as initializer] (drop-while #(str/starts-with? (n/string %) "\"") body)
            forms (quoted value)]
        (when (and (= 1 (count initializer)) (:private (meta (n/sexpr var-node)))
                   (= :quote (some-> value n/tag)) (= :vector (some-> forms n/tag))
                   (every? (fn [node]
                             (or (identical? declaration node) (some #(identical? node %) uses)))
                           (filter #(and (symbol? (token %)) (= (name nom) (name (token %)))) (:nodes index))))
          (jvm-nodes forms))))))

(mu/defn- fresh-probe-lookups
  [tree :- [:fn n/node?] index :- :map context :- :map]
  (for [top (jvm-nodes tree)
        :let [{:keys [params result], :as f} (private-function top context)]
        :when (and (= '[ns-meta forms syms] params)
                   (= 'metabase.test/random-name (resolved-symbol 'mt/random-name context))
                   (= 'metabase.util.malli (get-in context [:aliases 'mu]))
                   (= 'metabase.util.malli.fn (get-in context [:aliases 'mu.fn]))
                   (= '(let [n (doto (create-ns (symbol (mt/random-name))) (.resetMeta ns-meta))]
                         (binding [*ns* n]
                           (refer-clojure)
                           (require '[metabase.util.malli :as mu] '[metabase.util.malli.fn :as mu.fn])
                           (doseq [form forms] (eval form)))
                         (into {} (map (fn [sym] [sym (clojure.core/deref (ns-resolve n sym))])) syms))
                      (n/sexpr result)))
        :let [calls (private-calls index f)
              inputs (mapv #(nth (jvm-nodes %) 2) calls)
              forms (when (seq calls) (private-literal-vector tree index context (first inputs) inputs))]
        :when (and (seq forms) (apply = (map token inputs))
                   (every? (fn [call]
                             (let [[_ metadata _ syms] (jvm-nodes call)
                                   names (some-> syms quoted n/sexpr)]
                               (and (= :map (n/tag metadata)) (every? #{:instrument/args} (keys (n/sexpr metadata)))
                                    (= :quote (n/tag syms)) (vector? names) (every? symbol? names)
                                    (not-any? namespace names))))
                           calls))
        lookup (walk-list result)
        :when (#{'eval 'ns-resolve} (form-op lookup context))]
    {:lookup lookup, :forms forms}))

(mu/defn- fixed-symbol-namespace :- [:maybe :symbol]
  [tree :- [:fn n/node?] context :- :map arg :- [:maybe [:fn n/node?]]]
  (let [[head & args] (jvm-nodes arg)
        op (token head)
        constructor (if (and (symbol? op) (= 1 (count args)))
                      (let [definitions (filter (fn [node]
                                                  (let [[_ name] (jvm-nodes node)]
                                                    (and (#{'defn 'defn-} (form-op node context)) (= (token name) op))))
                                                (jvm-nodes tree))
                            [_ _ params result :as definition] (jvm-nodes (first definitions))]
                        (when (and (= 1 (count definitions)) (= 4 (count definition))
                                   (= :vector (n/tag params)) (= 1 (count (jvm-nodes params))))
                          result))
                      arg)
        [_ ns-arg _ :as parts] (jvm-nodes constructor)]
    (when (and (= 'symbol (form-op constructor context)) (= 3 (count parts)) (string? (token ns-arg)))
      (symbol (token ns-arg)))))

(mu/defn- startup-inspection? :- :boolean
  [{:keys [parent], :as index} :- :map context :- :map node :- [:fn n/node?]]
  (let [[_ arg :as call] (jvm-nodes node)
        source (loop-source index context node (symbol-token arg) #(= (token arg) (token %)))
        top (last (take-while #(not= :forms (n/tag %)) (take-while some? (iterate parent node))))
        [_ hook] (jvm-nodes top)]
    (boolean (and (= 2 (count call)) (= 'ns-interns (form-op node context))
                  (= 'all-ns (form-op source context)) (= 1 (count (jvm-nodes source)))
                  (= 'methodical.core/defmethod (form-op top context))
                  (= 'mb.hawk.hooks/before-run (resolved-symbol (token hook) context))))))

(mu/defn- proxy-registration-lookup? :- :boolean
  [index :- :map context :- :map node :- [:fn n/node?]]
  (let [parents (take-while some? (iterate (:parent index) node))
        [lookup attempt binding-vector anon keep-form registration guard definition] parents
        [local-op bindings] (jvm-nodes anon)
        [_ local-init] (jvm-nodes bindings)
        registration-parts (jvm-nodes registration)
        {:keys [params result], :as f} (when definition (private-function definition context))]
    (boolean
     (and (= '(resolve env %) (n/sexpr lookup))
          (= 'try (form-op attempt context)) (identical? node (second (jvm-nodes attempt)))
          (= :fn (some-> anon n/tag)) (= 'let (resolved-symbol (token local-op) context))
          (identical? bindings binding-vector) (identical? local-init attempt) (= 2 (count (jvm-nodes bindings)))
          (= 'keep (form-op keep-form context)) (identical? anon (second (jvm-nodes keep-form)))
          (= 2 (count (jvm-nodes keep-form)))
          (= 'swap! (form-op registration context)) (= 5 (count registration-parts))
          (identical? keep-form (nth registration-parts 3))
          (= '[compiled-targets into syms] (mapv token (keep-indexed #(when (#{1 2 4} %1) %2) registration-parts)))
          (= 'when-not (form-op guard context)) (identical? registration (last (jvm-nodes guard)))
          (identical? result guard) (= '[env syms] params)
          (when-let [[call :as calls] (private-calls index f)]
            (let [macro-node ((:parent index) call)
                  [_ nom macro-params] (->> (jvm-nodes macro-node)
                                            (remove #(or (= :map (n/tag %)) (str/starts-with? (n/string %) "\""))))]
              (and (= 1 (count calls)) (= 'defmacro (form-op macro-node context))
                   (= 'with-dynamic-fn-redefs (token nom)) (= '[bindings & body] (n/sexpr macro-params))
                   (= '[&env (take-nth 2 bindings)] (mapv n/sexpr (rest (jvm-nodes call)))))))))))

(mu/defn- reexport-watch-inspections [tree :- [:fn n/node?] context :- :map]
  ;; Accept only a scan that returns a Var with the matching existing re-export watch.
  (for [node (jvm-nodes tree)
        :let [{:keys [params result]} (private-function node context)]
        :when (and (= '[a-var] params) (= 'let (form-op result context))
                   (= 'ns-interns (resolved-symbol 'ns-interns context))
                   (= '(let [watching (fn [vars]
                                        (some (fn [v]
                                                (when-let [watch (get (.getWatches v) a-var)]
                                                  (when (potemkin-link? watch) v))) vars))
                             meta-ns (:ns (meta a-var))]
                         (or (.get sources a-var)
                             (when (instance? Namespace meta-ns)
                               (watching (vals (ns-interns meta-ns))))
                             (when-not (identical? meta-ns (.ns a-var))
                               (watching (mapcat (comp vals ns-interns) (all-ns))))
                             (.get sources a-var)))
                      (n/sexpr result)))
        inspected (walk-list result)
        :when (or (= 'ns-interns (form-op inspected context)) (= 'ns-interns (token inspected)))]
    inspected))

(mu/defn- repair-pass-names :- [:maybe [:set :string]] [{:keys [base tested]} :- :map]
  (when (every? #(and (string? %) (re-matches revision %)) [base tested])
    (let [values (for [rev (distinct [base tested])
                       :let [source (git ["show" (str rev ":src/metabase/agent_lib/representations/repair.clj")])
                             tree (parser/parse-string-all source)
                             definitions (for [node (jvm-nodes tree)
                                               :let [[op nom & body] (jvm-nodes node)]
                                               :when (and (= 'def (token op))
                                                          (= 'structural-passes (some-> nom n/sexpr)))]
                                           (some-> (last body) n/sexpr))]]
                   (when (= 1 (count definitions)) (first definitions)))]
      (when (every? #(and (set? %) (seq %) (every? string? %)) values)
        (apply set/union values)))))

(mu/defn- loop-symbol-targets :- [:maybe [:set :symbol]]
  [index :- :map context :- :map node :- [:fn n/node?] string-constants :- :map]
  (let [[_ scope & args] (jvm-nodes node)
        lookup-ns (some-> scope quoted symbol-token)
        constructor (last args)
        [_ str-form :as constructor-parts] (jvm-nodes constructor)
        [_ current suffix :as str-parts] (jvm-nodes str-form)
        local (symbol-token current)]
    (when (and lookup-ns (#{1 2} (count args)) (string? (token suffix)) local
               (= 'symbol (form-op constructor context)) (= 2 (count constructor-parts))
               (= 'str (form-op str-form context)) (= 3 (count str-parts)))
      (let [source (loop-source index context node local #(= local (token %)))
            form (some-> source n/sexpr)
            candidates (cond
                         (and (coll? form) (every? string? form)) form
                         (and (seq? form) (= 'clojure.core/deref (first form)) (= 2 (count form)))
                         (let [[op var-name :as var-form] (second form)]
                           (when (and (= 'var op) (= 2 (count var-form)))
                             (string-constants (resolved-symbol var-name context)))))]
        (when (seq candidates)
          (into #{lookup-ns} (keep #(some-> (symbol (str % (token suffix))) namespace symbol)) candidates))))))

(def ^:private shared-registry-ops
  '#{metabase.health-inspector.core/register-check!
     metabase.metabot.tools.error/defrecoverable
     metabase.mq.core/def-queue!
     metabase.mq.queue.registry/def-queue!
     metabase.util.malli.registry/def
     metabase.util.malli.registry/register!
     metabase.models.interface/define-simple-hydration-method
     metabase.models.interface/define-batched-hydration-method})

(def ^:private test-inventory-ops
  '#{dev.deps-graph/module->test-files
     dev.deps-graph/source-filenames->relevant-test-filenames
     mage.modules/module->test-paths})

(mu/defn- source-evidence :- :map
  [path :- :string source :- :string {:keys [model-targets directory-targets string-constants]} :- :map]
  (let [tree (parser/parse-string-all source)
        index (delay (source-index tree))
        decl (declaration source)
        {:keys [namespace static], :as context} (namespace-context decl)
        watch-inspections (delay (reexport-watch-inspections tree context))
        fresh-probes (delay (fresh-probe-lookups tree @index context))
        ns-node (some #(when (= 'ns (form-op % context)) %) (jvm-nodes tree))
        locations (select-keys (static-locations ns-node) static)
        references (volatile! locations)
        unresolved (volatile! [])
        classpath-lookups (volatile! [])
        discovery-lookups (volatile! [])
        inventory-lookups (volatile! [])
        route-lookups (volatile! [])
        registers-routes? (volatile! false)
        extension-lookups (volatile! [])
        driver-registrations (volatile! #{})
        proxy-targets (volatile! #{})
        registers-globally? (volatile! false)
        shared-registry? (volatile! false)
        global-registrations (volatile! [])]
    (require-evidence (symbol? namespace) (str "Missing namespace declaration: " path))
    (require-evidence (and (= static (set (keys locations))) (every? pos-int? (vals locations)))
                      (str "Missing static dependency location: " path))
    (letfn [(dependency [sym line]
              (when sym (vswap! references #(if (contains? % sym) % (assoc % sym line)))))
            (walk [node syntax-quoted?]
              (when-not (module-source/skip-node? node)
                (let [tag (n/tag node)
                      children (jvm-nodes node)
                      head (first children)
                      op (resolved-symbol (token head) context)
                      dataset-impl? (= 'metabase.test.data.impl namespace)
                      line (:row (meta node) 1)]
                  (when (and (= :list tag) (not syntax-quoted?) (symbol? op))
                    (when (shared-registry-ops op)
                      (vreset! shared-registry? true))
                    (when (or (shared-registry-ops op)
                              (#{'metabase.settings.models.setting.multi-setting/define-multi-setting
                                 'metabase.settings.models.setting.multi-setting/define-multi-setting-impl} op)
                              (#{"defsetting" "defmethod" "prefer-method" "prefer-method!" "derive" "derive!"
                                 "alter-var-root" "defenterprise" "defenterprise-schema" "register!" "register-check!"
                                 "register-clause!" "register-provider!"} (name op)))
                      (vreset! registers-globally? true))
                    (when (#{'metabase.premium-features.core/defenterprise
                             'metabase.premium-features.core/defenterprise-schema
                             'metabase.premium-features.defenterprise/defenterprise
                             'metabase.premium-features.defenterprise/defenterprise-schema} op)
                      (let [args (drop 2 children)
                            args (if (and (= "defenterprise-schema" (name op)) (= :- (token (first args))))
                                   (drop 2 args)
                                   args)
                            target (if (string? (token (first args))) (second args) (first args))]
                        (dependency (symbol-token target) line))))
                  (cond
                    (= :eval tag) (throw (ex-info "Reader evaluation is not supported" {:line line}))
                    (or (= :quote tag) (and (= :list tag) (#{'ns 'quote 'clojure.core/quote} op))) nil
                    (= :token tag)
                    (let [value (token node)]
                      (when (= :api/endpoints value)
                        (vswap! route-lookups conj line))
                      (when-let [sym (resolved-symbol value context)]
                        (dependency (some-> (clojure.core/namespace sym) symbol) line)
                        (when (test-inventory-ops sym)
                          (vswap! inventory-lookups conj line))
                        (when (#{'metabase.api.macros/defendpoint 'metabase.api.macros/update-ns-endpoints!
                                 'metabase.api.macros/reset-ns-routes!} sym)
                          (vreset! registers-routes? true))
                        (when (#{'metabase.api.macros/ns-routes 'metabase.api.macros/find-route
                                 'metabase.api.macros/find-route-fn} sym)
                          (let [call ((:parent @index) node)
                                [head arg] (jvm-nodes call)]
                            (if-let [target (when (and (#{:list :fn} (some-> call n/tag)) (identical? node head))
                                              (some-> arg quoted symbol-token))]
                              (dependency target line)
                              (vswap! route-lookups conj line))))
                        (when (and (not syntax-quoted?) (lookup? sym)
                                   (not (and (= 'ns-interns sym) (some #(identical? node %) @watch-inspections)))
                                   (not (enclosing-let-init @index context node sym))
                                   (not (local-declaration? @index context node))
                                   (not (and (= 'the-ns sym) (discovered-namespace? @index context node node))))
                          (if (and (#{'metabase.classloader.core/require 'metabase.classloader.impl/require} sym)
                                   (driver-extension-load? @index context node))
                            (vswap! extension-lookups conj line)
                            (vswap! unresolved conj {:line line, :form (n/string node)})))))
                    (and (= :list tag) (not syntax-quoted?)
                         (#{'metabase.driver/register! 'metabase.driver.impl/register!} op))
                    (do
                      (if-let [driver (registered-driver-target context (second children))]
                        (vswap! driver-registrations conj driver)
                        (vswap! unresolved conj {:line line, :form (n/string node)}))
                      (doseq [arg (rest children)] (walk arg syntax-quoted?)))
                    (and (= :list tag) syntax-quoted? (= dataset-resolver op))
                    (when-not (dataset-expansion? @index context node)
                      (vswap! unresolved conj {:line line, :form (n/string node)}))
                    (and (= :list tag) (not syntax-quoted?)
                         (or (lookup? op) (and dataset-impl? (= 'resolve-dataset-definition op)))
                         (not (enclosing-let-init @index context node op)))
                    (do
                      (doseq [arg (rest children)] (walk arg syntax-quoted?))
                      (if-let [targets (or (when (or (= dataset-resolver op) (and dataset-impl? (= 'resolve-dataset-definition op)))
                                             (or (dataset-targets @index context node (rest children))
                                                 (when (and dataset-impl?
                                                            (= '('metabase.test.data.dataset-definitions (symbol dataset-name))
                                                               (map n/sexpr (rest children)))
                                                            (some (fn [outer]
                                                                    (and (= 'defn (form-op outer context))
                                                                         (#{'drop-dataset! 'test-drop-dataset}
                                                                          (token (second (jvm-nodes outer))))))
                                                                  (take-while some? (iterate (:parent @index) node))))
                                                   #{dataset-definitions})))
                                           (when (and (#{'resolve 'requiring-resolve 'clojure.core/resolve 'clojure.core/requiring-resolve} op)
                                                      (= dataset-resolver (some-> (second children) quoted symbol-token)))
                                             (let [outer ((:parent @index) node)]
                                               (when (and (identical? node (first (jvm-nodes outer)))
                                                          (= 1 (count (rest children))))
                                                 (some-> (dataset-targets @index context outer (rest (jvm-nodes outer)))
                                                         (conj 'metabase.test.data.impl)))))
                                           (when-not (and (#{'resolve 'requiring-resolve 'clojure.core/resolve 'clojure.core/requiring-resolve} op)
                                                          (let [target (some-> (second children) quoted symbol-token)]
                                                            (or (= dataset-resolver target) (cli-dataset-helpers target))))
                                             (literal-targets op (rest children) context))
                                           (when (#{'ns-resolve 'clojure.core/ns-resolve} op)
                                             (or (when (dataset-resolver-body? @index context node) #{dataset-definitions})
                                                 (loop-symbol-targets @index context node string-constants)
                                                 (when (some #(identical? node (:lookup %)) @fresh-probes) #{}))))]
                        (doseq [target targets] (dependency target line))
                        (cond
                          (and (#{'ns-interns 'clojure.core/ns-interns} op)
                               (= 'metabase.test-runner namespace)
                               (startup-inspection? @index context node)) nil

                          (and (= 'ns-interns op) (some #(identical? node %) @watch-inspections)) nil

                          (and (= 2 (count children))
                               (#{'ns-interns 'clojure.core/ns-interns} op)
                               (discovered-namespace? @index context node (second children)))
                          (vswap! discovery-lookups conj line)

                          (and (= 'resolve op) (proxy-registration-lookup? @index context node)) nil

                          (#{'resolve 'clojure.core/resolve} op)
                          (if-let [target (fixed-symbol-namespace tree context (second children))]
                            (dependency target line)
                            (vswap! unresolved conj {:line line, :form (n/string node)}))

                          (#{'eval 'clojure.core/eval} op)
                          (if-let [forms (or (static-eval-forms @index context node)
                                             (some #(when (identical? node (:lookup %)) (:forms %)) @fresh-probes))]
                            (doseq [form forms] (walk form false))
                            (if-let [targets (generated-proxy-targets tree @index context node)]
                              (doseq [target targets]
                                (vswap! proxy-targets conj target)
                                (dependency (some-> target clojure.core/namespace symbol) line))
                              (vswap! unresolved conj {:line line, :form (n/string node)})))

                          (and (= 2 (count children)) model-targets
                               (#{'metabase.classloader.core/require 'metabase.classloader.impl/require} op)
                               (model-map-lookup @index context node (second children)))
                          (doseq [target model-targets] (dependency target line))

                          (and (= 2 (count children)) directory-targets
                               (#{'metabase.classloader.core/require 'metabase.classloader.impl/require} op))
                          (if-let [dirs (source-directory-lookup tree @index context node (second children))]
                            (doseq [target (mapcat directory-targets dirs)] (dependency target line))
                            (vswap! unresolved conj {:line line, :form (n/string node)}))

                          :else
                          (if-let [matches? (when (#{'the-ns 'clojure.core/the-ns} op)
                                              (bounded-namespace-lookup @index tree context node))]
                            (vswap! classpath-lookups conj [line matches?])
                            (vswap! unresolved conj {:line line, :form (n/string node)})))))
                    (and (#{:list :fn} tag) syntax-quoted? (symbol? op) (= "with-dynamic-fn-redefs" (name op)))
                    (let [ancestors (take-while #(and % (not (identical? % tree)))
                                                (iterate (:parent @index) node))
                          bindings (second children)
                          pairs (jvm-nodes bindings)]
                      (if (or (and (= :vector (some-> bindings n/tag)) (even? (count pairs))
                                   (every? symbol-token (take-nth 2 pairs)))
                              (some #(and (#{'eval 'clojure.core/eval} (form-op % context))
                                          (generated-proxy-targets tree @index context %))
                                    ancestors))
                        (vswap! proxy-targets conj (n/string (last ancestors)))
                        (vswap! unresolved conj {:line line, :form (n/string node)}))
                      (doseq [child children] (walk child true)))

                    (and (#{:list :fn} tag) (not syntax-quoted?) (symbol? op) (= "with-dynamic-fn-redefs" (name op)))
                    (let [binding-node (second children)
                          bindings (jvm-nodes binding-node)]
                      (if (and (= :vector (some-> binding-node n/tag)) (even? (count bindings))
                               (every? symbol-token (take-nth 2 bindings)))
                        (do
                          (doseq [[target replacement] (partition 2 bindings)]
                            (let [sym (resolved-symbol (token target) context)]
                              (vswap! proxy-targets conj sym)
                              (dependency (some-> sym clojure.core/namespace symbol) line))
                            (walk replacement syntax-quoted?))
                          (doseq [child (drop 2 children)] (walk child syntax-quoted?)))
                        (vswap! unresolved conj {:line line, :form (n/string node)})))
                    :else
                    (if-let [filter-names (when (and (= :list tag) (not syntax-quoted?))
                                            (or (classpath-lookup op children context)
                                                (when (#{'apply 'map 'clojure.core/apply 'clojure.core/map} op)
                                                  (classpath-collection-lookup @index context node))))]
                      (vswap! classpath-lookups conj [line filter-names])
                      (let [quoted? (case tag :syntax-quote true (:unquote :unquote-splicing) false syntax-quoted?)]
                        (doseq [child children] (walk child quoted?))))))))]
      (doseq [node (jvm-nodes tree)]
        (vreset! registers-globally? false)
        (walk node false)
        (when @registers-globally?
          ;; Enclosing forms can supply the values used to register, such as topics in a doseq.
          (vswap! global-registrations conj (n/string node)))))
    {:namespace namespace, :references @references, :unresolved @unresolved
     :classpath-lookups @classpath-lookups, :discovery-lookups @discovery-lookups
     :inventory-lookups @inventory-lookups, :shared-registry? @shared-registry?
     :route-lookups @route-lookups, :registers-routes? @registers-routes?
     :extension-lookups @extension-lookups, :driver-registrations @driver-registrations
     :proxy-targets @proxy-targets, :global-registrations @global-registrations}))

(mu/defn- source-table :- :map [inventory :- :map parsed :- :map]
  (let [entries (into (sorted-map)
                      (map (fn [[path blob]] [path (assoc (parsed blob) :blob blob)]))
                      inventory)
        namespaces (map :namespace (vals entries))]
    (require-evidence (= (count entries) (count (set namespaces))) "Duplicate test namespace declaration")
    entries))

(mu/defn- initialization-namespace? [nom :- :symbol]
  (or (#{'metabase.test 'metabase.test.redefs 'metabase.test-runner 'metabase.test.fixtures 'metabase.test.initialize} nom)
      (str/starts-with? (str nom) "metabase.test.initialize.")
      (str/starts-with? (str nom) "metabase.test-runner.")))

(mu/defn- reverse-edges :- :map [revision :- :string entries :- :map inventory-changes :- [:set :string]]
  (let [inventory-targets (keep #(get-in entries [% :namespace]) inventory-changes)
        enterprise? #(str/starts-with? % "enterprise/backend/test/")
        ;; A namespace loaded from another root already reaches this group through its loader.
        discovered (group-by (comp enterprise? key) entries)
        namespaces (map :namespace (vals entries))
        ;; Dynamic route readers can inspect endpoint metadata from either edition.
        route-sources (map :namespace (filter :registers-routes? (vals entries)))
        driver-targets (into (set (filter #(str/starts-with? (str %) "metabase.test.data.") namespaces))
                             (keep #(some-> % clojure.core/namespace symbol))
                             (mapcat :driver-registrations (vals entries)))]
    (reduce-kv (fn [index path {:keys [namespace references classpath-lookups discovery-lookups
                                       inventory-lookups route-lookups extension-lookups]}]
                 (reduce (fn [index [referenced line]]
                           (update index referenced (fnil conj [])
                                   {:consumer namespace, :path path, :line line, :revision revision}))
                         index
                         (concat references
                                 (for [[line matches?] classpath-lookups, target namespaces :when (matches? target)]
                                   [target line])
                                 (for [line discovery-lookups, [_ target] (discovered (enterprise? path))]
                                   [(:namespace target) line])
                                 (for [line inventory-lookups, target inventory-targets] [target line])
                                 (for [line route-lookups, target route-sources] [target line])
                                 (for [line extension-lookups, target driver-targets]
                                   [target line]))))
               {}
               entries)))

(mu/defn- closure :- :map [seeds :- :map edges :- :map]
  (loop [pending (into clojure.lang.PersistentQueue/EMPTY (keys seeds))
         reasons seeds]
    (if-let [nom (peek pending)]
      (let [next-edges (remove #(contains? reasons (:consumer %)) (edges nom))]
        (recur (into (pop pending) (distinct (map :consumer next-edges)))
               (into reasons (map (fn [{:keys [consumer], :as edge}]
                                    [consumer (assoc (dissoc edge :consumer) :via nom)]))
                     next-edges)))
      reasons)))

(mu/defn- change-seeds :- :map [changes :- [:vector :map] {:keys [base tested]} :- :map]
  (into (sorted-map)
        (mapcat (fn [{:keys [path old-namespace new-namespace]}]
                  (cond-> []
                    old-namespace (conj [old-namespace {:path path, :revision base}])
                    new-namespace (conj [new-namespace {:path path, :revision tested}]))))
        changes))

(mu/defn- graph-result :- :map [{:keys [identity changes old-inventory new-inventory sources]} :- :map]
  (let [bounds {:model-targets (load-model-targets identity)
                :directory-targets (production-directory-targets identity)
                :string-constants {'metabase.agent-lib.representations.repair/structural-passes (repair-pass-names identity)}}
        paths-by-blob (set/map-invert (merge old-inventory new-inventory))
        ;; A blob can live on only the old side of a modified path.
        paths-by-blob (merge (set/map-invert old-inventory) paths-by-blob)
        parsed (into {}
                     (map (fn [[blob source]]
                            (let [path (paths-by-blob blob)]
                              (try
                                [blob (source-evidence path source bounds)]
                                (catch Exception e
                                  (throw (ex-info (str path ": " (ex-message e)) {} e)))))))
                     sources)
        old-entries (source-table old-inventory parsed)
        new-entries (source-table new-inventory parsed)
        seeds (change-seeds changes identity)
        inventory-changes (into #{} (keep (fn [{:keys [path old-namespace new-namespace]}]
                                            (when (not= old-namespace new-namespace) path))) changes)
        edges (merge-with into
                          (reverse-edges (:base identity) old-entries inventory-changes)
                          (reverse-edges (:tested identity) new-entries inventory-changes))
        reached (closure seeds edges)
        surviving (set (map :namespace (vals new-entries)))
        unresolved (for [entries [old-entries new-entries]
                         [path {:keys [unresolved]}] entries
                         {:keys [line form]} unresolved]
                     (format "%s:%d: %s" path line form))]
    (when (seq unresolved)
      (throw (ex-info (str "Unresolved namespace lookup at " (first unresolved))
                      {:unresolved (vec (distinct unresolved))})))
    (doseq [path (map :path changes)]
      (require-evidence (= (get-in old-entries [path :proxy-targets] #{}) (get-in new-entries [path :proxy-targets] #{}))
                        (str "Changed global proxy registrations: " path))
      (require-evidence (= (get-in old-entries [path :global-registrations] [])
                           (get-in new-entries [path :global-registrations] []))
                        (str "Changed global registrations: " path)))
    ;; Registry readers need not require the namespace that supplies the registered value.
    (when-let [path (first (for [entries [old-entries new-entries]
                                 [path {:keys [namespace shared-registry?]}] entries
                                 :when (and shared-registry? (reached namespace))]
                             path))]
      (throw (ex-info (str "Changed inputs to global registrations: " path) {})))
    (require-evidence (not-any? initialization-namespace? (keys reached)) "Changed a dependency of global test initialization")
    (require-evidence (every? reached (keys seeds)) "Selection graph is missing a seed")
    (doseq [[nom reason] reached, :let [via (:via reason)]]
      (require-evidence (if via
                          (and (reached via) (some #(= (assoc (dissoc reason :via) :consumer nom) %) (edges via)))
                          (= reason (seeds nom)))
                        (str "Invalid graph reason for " nom))
      (require-evidence (every? #(reached (:consumer %)) (edges nom)) (str "Missing graph consumer of " nom)))
    {:identity identity
     :changes changes
     :coverage {:base (update-vals old-entries #(select-keys % [:blob :namespace]))
                :tested (update-vals new-entries #(select-keys % [:blob :namespace]))}
     :affected (select-keys reached surviving)
     :reasons reached}))

(mu/defn selection-plan :- :map
  "Return selection evidence for the exact Git revisions in `request`, or a fallback reason."
  [request :- :map]
  (try
    (graph-result (git-inputs request))
    (catch Exception e
      (merge {:fallback (ex-message e)} (select-keys (ex-data e) [:unresolved])))))

(defn- valid-inventory? [entries]
  (and (map? entries)
       (= (count entries) (count (set (map :namespace (vals entries)))))
       (every? (fn [[path {:keys [blob namespace]}]]
                 (and (string? path) (re-matches source-path path)
                      (string? blob) (re-matches revision blob)
                      (symbol? namespace) (simple-symbol? namespace)))
               entries)
       (every? (fn [root] (some #(str/starts-with? % (str root "/")) (keys entries))) roots)))

(defn- evidence-diff [old-entries new-entries]
  (into {}
        (keep (fn [path]
                (let [{old-blob :blob old-ns :namespace} (old-entries path)
                      {new-blob :blob new-ns :namespace} (new-entries path)]
                  (when (not= old-blob new-blob)
                    [path {:path path, :status (cond (not old-blob) :A (not new-blob) :D :else :M)
                           :old-blob old-blob, :new-blob new-blob
                           :old-namespace old-ns, :new-namespace new-ns}]))))
        (set/union (set (keys old-entries)) (set (keys new-entries)))))

(defn- validate-plan! [{:keys [identity changes coverage affected reasons], :as plan} expected tested-inventory]
  (require-evidence (= expected identity) "Selection plan identity does not match this run")
  (let [{old-entries :base new-entries :tested} coverage]
    (require-evidence (and (valid-inventory? old-entries) (valid-inventory? new-entries)
                           (= tested-inventory (update-vals new-entries :blob)))
                      "Selection inventory is incomplete or differs from the checkout")
    (require-evidence (and (vector? changes) (seq changes)
                           (= (count changes) (count (set (map :path changes))))
                           (= (evidence-diff old-entries new-entries) (into {} (map (juxt :path clojure.core/identity)) changes)))
                      "Selection changes do not match the inventories")
    (check-eligible-paths (mapv :path changes) (snapshot-patterns (:tested expected)))
    (let [seeds (change-seeds changes expected)
          surviving (set (map :namespace (vals new-entries)))]
      (require-evidence (and (map? reasons) (map? affected)
                             (= seeds (select-keys reasons (keys seeds)))
                             (= affected (select-keys reasons surviving)))
                        "Selection reasons do not cover the seeds and affected namespaces")
      (doseq [[nom {:keys [via path revision line], :as reason}] reasons]
        (require-evidence
         (and (or (= (:base expected) revision) (= (:tested expected) revision))
              (= nom (get-in (if (= (:base expected) revision) old-entries new-entries) [path :namespace]))
              (if via (and (contains? reasons via) (pos-int? line)) (= reason (seeds nom))))
         (str "Invalid selection reason for " nom)))
      (loop [pending (seq (keys seeds)), reached (set (keys seeds)), consumers (group-by (comp :via val) reasons)]
        (if-let [nom (first pending)]
          (let [children (remove reached (map key (get consumers nom)))]
            (recur (concat (next pending) children) (into reached children) (dissoc consumers nom)))
          (require-evidence (= reached (set (keys reasons))) "Disconnected selection reason chain")))))
  plan)

(defn- checked-head! [tested]
  (require-evidence (= tested (str/trim (git ["rev-parse" "HEAD"]))) "Selection revision differs from checkout HEAD"))

(defn write-plan!
  "Write a verified plan for the exact checkout. Leave no plan on fallback."
  [{:keys [file] :as request}]
  (let [{:keys [tested] :as expected} (identity-evidence request)
        _ (checked-head! tested)
        {:keys [fallback] :as plan} (selection-plan request)]
    (if fallback
      (println "Backend test selection fallback:" fallback)
      (do
        (validate-plan! plan expected (inventory tested))
        (spit file (pr-str plan))))))

(defn verified-plan
  "Return verified selection evidence, or a reason to use original discovery."
  [{:keys [file digest] :as request}]
  (try
    (require-evidence (and file (.isFile (io/file file))) "Missing selection plan file")
    (let [{:keys [tested] :as expected} (identity-evidence request)
          _ (checked-head! tested)
          bytes (Files/readAllBytes (.toPath (io/file file)))
          actual (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") bytes))
          _ (require-evidence (= digest actual) "Selection plan digest does not match")]
      (with-open [input (PushbackReader. (StringReader. (String. bytes StandardCharsets/UTF_8)))]
        (let [plan (edn/read input)
              eof (Object.)]
          (require-evidence (identical? eof (edn/read {:eof eof} input)) "Extra forms in selection plan")
          (require-evidence (str/blank? (git (into ["--no-optional-locks" "status" "--porcelain" "--untracked-files=all" "--"] roots)))
                            "Test sources differ from the tested checkout")
          (validate-plan! plan expected (inventory tested)))))
    (catch Exception e
      {:fallback (ex-message e)})))

(mu/defn- replay-graph :- :map [identity :- :map base :- :map tested :- :map]
  (try
    (let [paths (sort (set/union (set (keys base)) (set (keys tested))))
          changed (filterv #(not= (base %) (tested %)) paths)
          _ (check-eligible-paths changed [])
          changed-set (set changed)
          old-inventory (into {} (map (fn [[path _]] [path (str "base:" path)])) base)
          new-inventory (into {}
                              (map (fn [[path _]] [path (if (changed-set path) (str "tested:" path) (old-inventory path))]))
                              tested)
          sources (merge (into {} (map (fn [[path blob]] [blob (base path)])) old-inventory)
                         (into {} (map (fn [[path blob]] [blob (tested path)])) new-inventory))
          raw (mapv (fn [path] {:path path, :old-blob (old-inventory path), :new-blob (new-inventory path)}) changed)]
      (graph-result {:identity identity
                     :changes (checked-changes raw old-inventory new-inventory sources)
                     :old-inventory old-inventory
                     :new-inventory new-inventory
                     :sources sources}))
    (catch Exception e
      (merge {:fallback (ex-message e)} (select-keys (ex-data e) [:unresolved])))))

(mu/defn affected-namespaces :- :map
  "Replay namespace selection on two in-memory maps from source paths to source text."
  [base :- :map tested :- :map]
  (replay-graph {:base "base", :tested "tested"} base tested))

(mu/defn replay-edit :- :map
  "Replay a test edit against Git blobs without changing the checkout."
  [revision :- :string path :- :string change :- :string]
  (let [by-path (inventory revision)
        blobs (read-blobs (distinct (vals by-path)))
        base (update-vals by-path blobs)]
    (replay-graph {:base revision, :tested revision} base (update base path str change))))
