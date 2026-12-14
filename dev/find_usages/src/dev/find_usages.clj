(ns dev.find-usages
  "Finds what a change to something in the backend can affect. It takes the full name of any of these:

  - a var, as `metabase.events.core/publish-event!`
  - a Toucan model, as `:model/Card`
  - an event, as `:event/card-create`
  - a registered Malli schema, as `:metabase.lib.schema/query`
  - a key that Toucan hydrates, as `:can_write`

  It prints a line for each place, with the columns:

  1. how many hops it is away from the nearest of the names
  2. the kind of use
  3. `file:line`
  4. the var that the place is in, or the first line of the form when it defines none
  5. the name that is used there

  One walk goes through all of them, from each place to what is affected by the code around it:

  - what uses the vars that it defines, or the multimethod or the protocol that it implements
  - what uses the schema, or hydrates the key, that it defines
  - what uses the model that it is a hook of
  - what publishes the event that it handles, and what handles the event that it publishes

  It reads the index that [[index/write!]] leaves. Run it with `./bin/mage find-usages`."
  (:require
   [clojure.string :as str]
   [dev.find-usages.index :as index]))

(set! *warn-on-reflection* true)

;;;; Links

(defn- closure
  "The names that `links` lead to from `start`, with `start`."
  [links start]
  (loop [seen #{start}, todo [start]]
    (if-let [found (seq (remove seen (mapcat links todo)))]
      (recur (into seen found) (distinct found))
      seen)))

(defn- invert [m]
  (reduce-kv (fn [acc k vs] (reduce #(update %1 %2 (fnil conj #{}) k) acc vs)) {} m))

(defn- enterprise-pairs
  "From the var of each `defenterprise` to the ones of the same name, which run in its place or which it runs in place of."
  [index]
  (let [vars (into #{}
                   (comp (filter #(re-find #"/defenterprise(-schema)?$" (str (:macro %)))) (mapcat :names))
                   (:forms index))]
    (into {}
          (for [[_ same] (group-by #(last (str/split % #"/" 2)) vars), v same]
            [v (remove #{v} same)]))))

(defn- topic-of-handler?
  "Whether the keyword use is the topic of one of the `handlers`, which are numbers of forms."
  [handlers {:keys [form calls]}]
  (and (handlers form) (str/ends-with? (str (first calls)) "/defmethod")))

(defn- publish? [v]
  (index/publish? {:var v}))

(defn- model-kind
  "The kind of a use of a model inside `calls`, by the innermost call that makes it one."
  [calls]
  (or (some index/toucan-kind calls)
      (when (some-> (first calls) (str/ends-with? "/defmethod"))
        :method)
      :other))

(defn- affected-by-form
  "From the number of a form to what is affected when its code is: names, and `[:publishers event]` for an event that it
  handles and `[:handlers event]` for one that it publishes."
  [{:keys [forms uses keywords derived]} handlers]
  (let [models-of #(filter (fn [kw] (str/starts-with? kw "model/")) (closure derived %))
        events-of #(filter (fn [kw] (str/starts-with? kw "event/")) (closure derived %))
        by-form   #(update-vals (group-by first %) (fn [pairs] (into #{} (map second) pairs)))
        own       (by-form (concat (for [[form {:keys [names]}] (map-indexed vector forms), v names]
                                     [form v])
                                   (for [[v uses] uses, :when (not (publish? v))
                                         [form _ kind] uses, :when (#{:method :implement} kind)]
                                     [form v])
                                   (for [[kw uses] keywords, {:keys [form defines?]} uses, :when defines?]
                                     [form (str ":" kw)])
                                   (for [[kw uses] keywords
                                         use       uses
                                         event     (if (topic-of-handler? handlers use) (events-of kw) [])]
                                     [(:form use) [:publishers event]])))]
    (merge-with into
                own
                (by-form (for [[kw uses]            keywords
                               {:keys [form calls]} uses
                               :when                (and (str/starts-with? kw "event/") (some publish? calls))]
                           [form [:handlers kw]]))
                ;; a method of a multimethod that is not ours, as `t2/table-name` is, is as good as a hook
                (by-form (for [[kw uses]            keywords
                               {:keys [form calls]} uses
                               :let                 [kind (model-kind calls)]
                               :when                (or (= kind :hook)
                                                        (and (= kind :method) (empty? (own form))))
                               model                (models-of kw)]
                           [form (str ":" model)])))))

(defn- model-uses [{:keys [keywords]} parents model]
  (for [kw                        (closure parents model)
        {:keys [form line calls]} (get keywords kw)
        :let                      [kind (model-kind calls)]
        :when                     (or (= kw model) (#{:hook :method} kind))]
    [form line (if (= kw model) kind :hook) (str ":" kw)]))

(defn- event-uses
  "The uses of `event` with the handlers of the topics that it derives, and the places that publish a topic which is not
  written there."
  [{:keys [keywords computed]} parents handlers event]
  (concat (for [kw    (closure parents event)
                use   (get keywords kw)
                :let  [call    (first (remove #(str/starts-with? % "clojure.core/") (:calls use)))
                       handle? (topic-of-handler? handlers use)]
                :when (or (= kw event) handle?)]
            [(:form use)
             (:line use)
             (cond
               handle?                                   :handle
               (some publish? (:calls use))              :publish
               (some-> call (str/ends-with? "/derive!")) :derive
               :else                                     :other)
             (str ":" kw)])
          (for [[form line] computed]
            [form line :maybe (str ":" event)])))

(defn links
  "What [[usages]] follows: the `:forms` of the index, the `:affected` of [[affected-by-form]], and as `:uses` a function
  from what is in it to its uses, as `[form line kind name]`."
  [{:keys [forms uses keywords exports derived] :as index}]
  (let [handlers (into #{} (for [[v uses] uses, :when (publish? v), [form _ kind] uses, :when (= kind :method)] form))
        affected (affected-by-form index handlers)
        parents  (invert derived)
        imports  (invert exports)
        pairs    (enterprise-pairs index)
        ;; a schema or a hydration key that is defined along with a var changes with it
        along    (index/multimap (for [names (map #(filter string? %) (vals affected))
                                       kw    names, :when (str/starts-with? kw ":")
                                       v     names, :when (not (str/starts-with? v ":"))]
                                   [v kw]))
        direct   (fn [full-name]
                   (let [kw (subs full-name 1)]
                     (cond
                       (not (str/starts-with? full-name ":")) (map #(conj % full-name) (get uses full-name))
                       (str/starts-with? kw "model/")         (model-uses index parents kw)
                       (str/starts-with? kw "event/")         (event-uses index parents handlers kw)
                       :else
                       (let [hydration (second (re-find #"^hydrate/(.+)$" kw))]
                         (for [{:keys [form line defines?]} (get keywords kw)]
                           [form line (cond defines? :define, hydration :hydrate, :else :use) (str ":" (or hydration kw))])))))]
    {:forms    forms
     :affected affected
     :uses     (fn [start]
                 (if (vector? start)
                   (let [[side event] start
                         kind-of      {:publishers :publish, :handlers :handle}]
                     (filter (fn [[_ _ kind]] (= kind (kind-of side))) (event-uses index parents handlers event)))
                   (mapcat direct (closure #(concat (exports %) (imports %) (pairs %) (along %)) start))))}))

;;;; Walk

(def ^:private last-kinds
  "The kinds of use that the walk does not go on from. Most say how the name does its work, so what they affect is the
  name itself. A `:maybe` is there for every event, and what it affects would be too."
  #{:method :implement :define :hook :handle :derive :maybe})

(defn usages
  "The places that use one of `names`, and those that are affected by them in turn, up to `hops` away, or all for nil. A
  form is listed at the hop that reaches it first."
  [{:keys [forms affected uses]} names hops]
  (let [start (distinct (map #(str/replace % #"^:([^/]+)$" ":hydrate/$1") names))]
    (loop [hop 1, todo start, seen (set start), reached #{}, acc []]
      (if (or (empty? todo) (and hops (< (long hops) hop)))
        acc
        (let [found (distinct (mapcat uses todo))
              fresh (remove (comp reached first) found)
              more  (distinct (remove seen (mapcat affected (for [[form _ kind] found, :when (not (last-kinds kind))]
                                                              form))))]
          (recur (inc hop)
                 more
                 (into seen more)
                 (into reached (map first) fresh)
                 (into acc
                       (map (fn [[form line kind full-name]]
                              (let [{:keys [file names label]} (nth forms form)]
                                {:hop hop, :kind kind, :file file, :line line
                                 :in  (or (not-empty (str/join " " names)) label), :name full-name})))
                       fresh)))))))

;;;; Command

(def ^:private default-hops 3)

(defn- test-file? [file]
  (boolean (re-find #"(^|/)test/" file)))

(defn find!
  "Prints the places that a change to any of `:names` can affect, up to `:hops` away, the nearest first."
  [{:keys [dir names hops], :or {dir "."}}]
  (doseq [full-name names]
    (when-not (re-find #"^(:[^:/]+(/.+)?|[^:/]+/.+)$" full-name)
      (throw (ex-info (str full-name " is not a full name, as metabase.events.core/publish-event!, :model/Card, :event/card-create,"
                           " :metabase.lib.schema/query and :can_write are") {}))))
  (let [links  (links (index/read! dir))
        places (usages links names (or hops default-hops))]
    (binding [*out* *err*]
      (doseq [full-name names, :when (empty? (usages links [full-name] 1))]
        (println (str "Nothing uses " full-name ". Check that the name is right and in full.")))
      (when (and (not hops) (some #(= default-hops (:hop %)) places))
        (println (str "Stopped after " default-hops " hops. Give a larger --hops to go on."))))
    (doseq [{:keys [hop kind file line in] :as place}
            (sort-by (juxt :hop (comp test-file? :file) :kind :file :line) (distinct places))]
      (println (str/join "\t" [hop (name kind) (str file ":" line) in (:name place)])))
    (flush)))
