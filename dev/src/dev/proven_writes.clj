(ns dev.proven-writes
  "The build's half of the guard in [[metabase.util.recognitum.toucan]]: [[problems]] finds the code that can insert
  into or update a proven model without passing through a `u.rec/with-proven-write` that opens the model, or a
  `u.rec/with-unproven-write`, the named exception. The linter `:metabase/unproven-write` limits where that may stand."
  (:require
   [clj-kondo.core :as kondo]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [metabase.util :as u])
  (:import
   (java.io PushbackReader StringReader Writer)))

(set! *warn-on-reflection* true)

;;; ---------------------------------------------- Reading the code ----------------------------------------------

;; A token is a var usage or a keyword, as clj-kondo reports it, with the `:function` it is in: the symbol of a var, or
;; of a top-level form that defines none, such as `metabase.notification.api.notification/defendpoint:42`.

(defn- start [{:keys [row col]}] [row col])
(defn- end [{:keys [end-row end-col]}] [end-row end-col])

(defn- inside? [token span]
  (and (<= (compare (start span) (start token)) 0)
       (<= (compare (end token) (end span)) 0)))

(defn- qualified [ns name]
  (symbol (str ns) (str name)))

(defn- token-keyword [{:keys [ns name]}]
  (keyword (some-> ns str) (str name)))

(defn- with-function
  "The `tokens` of one file, each with its `:function`."
  [tokens]
  (let [forms (reduce (fn [forms usage]
                        (if (some->> (first forms) val (inside? usage))
                          forms
                          (assoc forms (start usage) usage)))
                      (sorted-map-by (comp - compare))
                      (sort-by (juxt start (comp - :end-row) (comp - :end-col))
                               (filter #(and (:to %) (not (:from-var %))) tokens)))]
    (for [{:keys [from from-var] :as token} tokens
          :let [{:keys [name row]} (when-not from-var (some-> (first (subseq forms >= (start token))) val))]]
      (assoc token :function (qualified from (or from-var (str name ":" row)))))))

(defn- analyze
  "The Clojure code under `paths`: its `:tokens`, the `:definitions` of its vars, and indexes of the tokens."
  [paths]
  (let [{:keys [var-usages var-definitions keywords]}
        ;; clj-kondo warns at each `methodical/defmethod` when the hooks of the libraries are not copied, as in CI
        (binding [*err* (Writer/nullWriter)]
          (:analysis (kondo/run! {:lint   paths
                                  ;; a cache would let an earlier run, of other code, change the answer
                                  :cache  false
                                  :config {:skip-comments true
                                           :analysis      {:keywords true}}})))
        tokens (->> (concat var-usages keywords)
                    ;; the calls that `some->` expands to have no position
                    (filter #(and (:row %) (not= :cljs (:lang %))))
                    (group-by :filename)
                    vals
                    (mapcat with-function)
                    ;; a re-export calls nothing, and clj-kondo resolves a call of one to the original
                    (remove #(str/starts-with? (name (:function %)) "import-vars:")))]
    {:tokens      tokens
     :definitions (u/index-by #(qualified (:ns %) (:name %)) var-definitions)
     :by-function (group-by :function tokens)
     :callers     (group-by #(qualified (:to %) (:name %)) (filter :to tokens))
     :keywords    (update-vals (group-by :filename (remove :to tokens))
                               #(into (sorted-map) (map (juxt start token-keyword)) %))}))

(defn- calls
  "The usages of the vars whose qualified name matches `pattern`."
  [{:keys [tokens]} pattern]
  (filter #(and (:to %) (re-matches pattern (str (:to %) "/" (:name %)))) tokens))

(defn- next-keywords [{:keys [keywords]} {:keys [filename] :as token}]
  (vals (subseq (get keywords filename (sorted-map)) > (start token))))

(defn- first-argument
  "The first argument of the call `usage`, after a `:conn` and its connection, or nil when it is not plain data."
  [{:keys [filename name-end-row name-end-col]}]
  (let [[line & more] (drop (dec name-end-row) (str/split-lines (slurp filename)))
        reader        (PushbackReader. (StringReader. (str/join "\n" (cons (subs line (dec name-end-col)) more))))]
    (try (let [arg (edn/read reader)]
           (if (= :conn arg)
             (do (edn/read reader) (edn/read reader))
             arg))
         (catch RuntimeException _ nil))))

(defn- models-in
  "The models that the code of `function` names, itself or through a var that holds them."
  [{:keys [by-function definitions]} function]
  (let [held-by (for [{:keys [to name]} (by-function function)
                      :let  [definition (definitions (qualified to name))]
                      :when (= 'clojure.core/def (:defined-by definition))]
                  (qualified to name))]
    (into #{}
          (comp (mapcat by-function) (remove :to) (map token-keyword) (filter #(= "model" (namespace %))))
          (cons function held-by))))

;;; ------------------------------------------- Writes and their callers -------------------------------------------

(defn- write-calls
  "The calls that insert into or update a model, each with its `:targets`, the models or tables it may write: the calls
  of Toucan, and those of a function that passes on the model it is given, whose own calls have no `:targets`."
  [{:keys [callers] :as code}]
  (loop [found (calls code #"toucan2\..*/(reducible-)?(insert|update|save).*"), writes [], passing #{}]
    (if (empty? found)
      writes
      (let [found (for [usage found
                        :let  [arg (first-argument usage)
                               arg (if (vector? arg) (first arg) arg)]]
                    (assoc usage :targets (if (keyword? arg) #{arg} (models-in code (:function usage)))))
            new   (into #{} (comp (filter (comp empty? :targets)) (map :function) (remove passing)) found)]
        (recur (mapcat callers new) (into writes found) (into passing new))))))

(defn- table-writes
  "HoneySQL's inserts and updates, each with its `:targets`."
  [{:keys [tokens] :as code}]
  (for [token (concat (filter #(and (not (:to %)) (#{:insert-into :update} (token-keyword %))) tokens)
                      (calls code #"honey\.sql\.helpers/(insert-into|update)"))]
    (assoc token :targets (set (take 1 (next-keywords code token))))))

(defn- reach
  "A map from each function that `step`, from a function to others, leads to from `functions` to the one before it."
  [step functions]
  (loop [seen (zipmap functions (repeat nil)), queue (into clojure.lang.PersistentQueue/EMPTY functions)]
    (if-let [f (peek queue)]
      (let [new (remove #(contains? seen %) (distinct (step f)))]
        (recur (into seen (map #(vector % f)) new) (into (pop queue) new)))
      seen)))

(def ^:private migrations
  "The namespaces of data migrations. They write tables by name, as the tables were when the migration was written, so
  they cannot use the sealed values and write functions of the current code."
  #"metabase\.app-db\.custom-migrations(\..*)?")

(defn- opened-models
  "The models that the `with-proven-write` or `with-unproven-write` of `usage` opens."
  [code {:keys [from] :as usage}]
  (into #{}
        (mapcat #(cond (keyword? %) [%]
                       (symbol? %)  (models-in code (qualified from %))))
        (tree-seq coll? seq (first-argument usage))))

(defn- proven-models
  "A map from each model that `proven-model!` names to its table."
  [code]
  (let [models (into #{} (mapcat #(models-in code (:function %)))
                     (calls code #"metabase\.util\.recognitum\.toucan/proven-model!"))
        tables (into {}
                     (comp (filter #(str/starts-with? (name (:function %)) "defmethod:"))
                           (remove :arity)
                           (map #(let [[model table] (next-keywords code %)] [model table])))
                     (calls code #"toucan2\..*/table-name"))]
    (into {} (map (juxt identity tables)) models)))

(defn- model-problems
  "The [[problems]] of one proven `model` with its `table`, given every write and the `openings` by function."
  [{:keys [callers]} writes openings [model table]]
  (let [proven?  (fn [{:keys [from function] :as token}]
                   (or (re-matches migrations (str from))
                       (some #(and (contains? (:models %) model) (inside? token %)) (openings function))))
        unproven (into {} (comp (filter #(some #{model table} (:targets %))) (remove proven?) (map (juxt :function identity)))
                       writes)
        above    (reach #(map :function (remove proven? (callers %))) (keys unproven))
        below    (u/group-by first second (for [f (keys above), caller (remove proven? (callers f))] [(:function caller) f]))
        ;; what a proven write calls, and so on down: it has a caller that proves it, even if it is in a cycle
        entered  (reach below (filter #(some proven? (callers %)) (keys above)))
        ;; with those that nothing calls first, the rest are in a cycle or below one that is reported
        suspects (sort-by (juxt #(some? (seq (callers %))) str) (remove #(contains? entered %) (keys above)))]
    (loop [[f & more] suspects, problems []]
      (if-not f
        problems
        (let [path  (vec (take-while some? (iterate above f)))
              lower (reach below [f])]
          (recur (remove #(contains? lower %) more)
                 (conj problems {:model model, :path path, :write (unproven (peek path))})))))))

(defn problems
  "A message for each function in the Clojure code under `paths` that reaches an insert or update of a proven model with
  no `u.rec/with-proven-write` or `u.rec/with-unproven-write` of that model around the write, or around a call on the
  way to it. Of a chain of such functions, only the highest: one that nothing calls, or that only functions in a cycle
  with it call."
  [paths]
  (let [{:keys [definitions by-function] :as code} (analyze paths)
        writes   (concat (write-calls code) (table-writes code))
        openings (group-by :function (map #(assoc % :models (opened-models code %))
                                          (calls code #"metabase\.util\.recognitum/with-(un)?proven-write")))
        found    (group-by (comp first :path) (mapcat #(model-problems code writes openings %) (proven-models code)))
        place    (fn [{:keys [filename row]}] (str filename ":" row))]
    (for [[f [{:keys [path write]} :as problems]] (sort-by key found)
          :let [models (str/join " " (sort (map :model problems)))]]
      (str f " (" (place (or (definitions f) (first (sort-by start (by-function f))))) ") can write " models
           " without a sealed value:\n  "
           (str/join "\n  -> " (conj path (if (:to write) (qualified (:to write) (:name write)) (token-keyword write))))
           " (" (place write) ")\n"
           "Call a write function of the model with a sealed value, or take a sealed value as an argument and write "
           "inside (u.rec/with-proven-write [" models "] <its type> [<the value>] ...)."))))
