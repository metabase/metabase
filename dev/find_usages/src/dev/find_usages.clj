(ns dev.find-usages
  "Five commands that find what a change to something in the backend can affect, one for each way that the code connects:

  - [[var!]], by var: calls, methods of a multimethod, implementations of a protocol, and `defenterprise` pairs
  - [[model!]], by `:model/...` keyword: Toucan reads, writes and hooks
  - [[event!]], by `:event/...` keyword: publishers and handlers
  - [[schema!]], by the keyword of a registered Malli schema
  - [[hydration!]], by the key that Toucan hydrates

  They share one contract. They take full names, and print a line for each place, with the columns:

  1. how many hops it is away from the name
  2. the kind of use
  3. `file:line`
  4. the var that the place is in, or the first line of the form when it defines none
  5. what is used there

  All but [[model!]] and [[event!]] go on through what uses each place: the callers of its var, of the multimethod or the
  protocol that it implements, what uses the schema or hydrates the key that it defines, and what publishes the event
  that it handles. A var in the fourth column can be given to [[var!]] to go on from there.

  Run them with `./bin/mage find-var-usages`, `find-model-usages`, `find-event-usages`, `find-schema-usages` and
  `find-hydration-usages`."
  (:require
   [clojure.string :as str]
   [dev.find-usages.index :as index]))

(set! *warn-on-reflection* true)

(defn- place
  "The result for a use in the form with the number `form`."
  [index hop kind form line what]
  (let [{:keys [file names label]} (nth (:forms index) form)]
    {:hop hop, :kind kind, :file file, :line line, :in (or (not-empty (str/join " " names)) label), :what what}))

;;;; Following names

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

(defn- publish? [v]
  (boolean (re-find #"^metabase\.events\.(core|impl)/publish-event!$" v)))

(defn- handled-events
  "The `[form event]` pairs of the methods that handle an event, under its own topic or one that it derives."
  [{:keys [uses keywords derived]}]
  (let [handlers (into #{} (for [[v uses] uses, :when (publish? v), [form _ kind] uses, :when (= kind :method)] form))]
    (for [[topic uses]         keywords
          {:keys [form calls]} uses
          :when                (and (handlers form) (str/ends-with? (str (first calls)) "/defmethod"))
          event                (closure derived topic)
          :when                (str/starts-with? event "event/")]
      [form event])))

(defn- names-by-form
  "From the number of a form to the names that its code runs under: the vars it defines, the multimethod or protocol that
  it implements, and the schemas, hydration keys and handled events, which start with a colon."
  [{:keys [forms uses keywords] :as index}]
  (update-vals (group-by first (concat (for [[form {:keys [names]}] (map-indexed vector forms), v names]
                                         [form v])
                                       (for [[v uses] uses, :when (not (publish? v))
                                             [form _ kind] uses, :when (#{:method :implement} kind)]
                                         [form v])
                                       (for [[kw uses] keywords, {:keys [form defines?]} uses, :when defines?]
                                         [form (str ":" kw)])
                                       (for [[form event] (handled-events index)]
                                         [form (str ":" event)])))
               #(into #{} (map second) %)))

(defn- keyword-uses
  "The `[form line kind what]` uses of the schema, hydration key or handled event `kw`."
  [index kw]
  (let [hydration (second (re-find #"^hydrate/(.+)$" kw))
        event?    (str/starts-with? kw "event/")]
    (for [{:keys [form line calls defines?]} (get (:keywords index) kw)
          :when (or (not event?) (some publish? calls))]
      [form line
       (cond defines? :define, hydration :hydrate, event? :publish, :else :use)
       (str ":" (or hydration kw))])))

(defn- follow
  "The places found from the name `start` hop after hopup to `hops` of them, or all for nil: the uses of a name, then
  those of every name that the code around them runs under. A form is listed at the hop that reaches it first."
  [index start hops]
  (let [exports   (:exports index)
        imports   (invert exports)
        pairs     (enterprise-pairs index)
        names     (names-by-form index)
        ;; a schema or a hydration key that is defined along with a var changes with it
        keywords  (index/multimap (for [names (vals names), kw names, :when (str/starts-with? kw ":")
                                        v     names, :when (not (str/starts-with? v ":"))]
                                    [v kw]))
        same      (fn [v] (closure #(concat (exports %) (imports %) (pairs %) (keywords %)) v))
        uses      (fn [start]
                    (for [used (same start)
                          use  (if (str/starts-with? used ":")
                                 (keyword-uses index (subs used 1))
                                 (map #(conj % used) (get (:uses index) used)))]
                      use))]
    (loop [hop 1, todo [start], seen #{start}, reached #{}, acc []]
      (let [found (remove (comp reached first) (distinct (mapcat uses todo)))]
        (if (or (empty? found) (and hops (< hops hop)))
          acc
          (let [more (distinct (remove seen (mapcat names (keep (fn [[form _ kind]]
                                                                  (when-not (#{:method :implement :define} kind) form))
                                                                found))))]
            (recur (inc hop)
                   more
                   (into seen more)
                   (into reached (map first) found)
                   (into acc (map (fn [[form line kind what]] (place index hop kind form line what))) found))))))))

;;;; Code

(defn var-usages
  "Every use of the var named `v`, under any name it is re-exported as, and of what uses it, up to `hops` away."
  [index v hops]
  (follow index v hops))

;;;; Models

(defn- toucan-kind
  "What a call of the var `v` does to the rows of a model, or nil when it is no Toucan call that takes one."
  [v]
  (when (re-find #"^(toucan2|metabase\.app-db)\." v)
    (condp re-find (last (str/split v #"/" 2))
      #"^(with-|do-)"                                                  nil
      #"^(define-|deftransforms)"                                      :hook
      #"!$"                                                            :write
      #"select|query|count|exists|sum|reducible|table-name|primary-key" :read
      nil)))

(defn- model-use
  "The kind of a use of a model inside `calls` and the call that makes it so, the innermost that does."
  [calls]
  (or (first (keep #(when-let [kind (toucan-kind %)] [kind %]) calls))
      (when (some-> (first calls) (str/ends-with? "/defmethod"))
        [:method (first calls)])
      [:other (or (first (remove #(str/starts-with? % "clojure.core/") calls)) (first calls) "a top-level form")]))

(defn model-usages
  "Every read, write, hook and other use of the model keyword named `model`, with the hooks of the traits it derives."
  [index model]
  (let [traits (disj (closure (invert (:derived index)) model) model)]
    (concat
     (for [{:keys [form line calls]} (get (:keywords index) model)
           :let                      [[kind what] (model-use calls)]]
       (place index 1 kind form line what))
     (for [trait                     traits
           {:keys [form line calls]} (get (:keywords index) trait)
           :let                      [[kind what] (model-use calls)]
           :when                     (#{:hook :method} kind)]
       (place index 1 :hook form line (str what " of :" trait))))))

;;;; Events

(defn event-usages
  "Every publisher and handler of the event keyword named `event`, with the handlers of the topics it derives, and the
  places that publish a topic which is not written there."
  [index event]
  (let [handlers (into #{}
                       (for [[v uses] (:uses index), :when (publish? v), [form _ kind] uses, :when (= kind :method)] form))
        topics   (disj (closure (invert (:derived index)) event) event)
        handles? (fn [{:keys [form calls]}]
                   (and (handlers form) (str/ends-with? (str (first calls)) "/defmethod")))]
    (concat
     (for [{:keys [form line calls] :as use} (get (:keywords index) event)
           :let                              [call (first (remove #(str/starts-with? % "clojure.core/") calls))]]
       (place index 1
              (cond
                (handles? use)                        :handle
                (some-> call publish?)                :publish
                (some-> call (str/ends-with? "/derive!")) :derive
                :else                                 :other)
              form line (or call "a top-level form")))
     (for [topic topics
           use   (get (:keywords index) topic)
           :when (handles? use)]
       (place index 1 :handle (:form use) (:line use) (str ":" topic)))
     (for [[form line] (:computed index)]
       (place index 1 :maybe form line "a topic that is not written here")))))

;;;; Schemas

(defn schema-usages
  "Every use of the registered schema whose keyword is named `schema`, and of what uses it, up to `hops` away."
  [index schema hops]
  (follow index (str ":" schema) hops))

;;;; Hydration

(defn hydration-usages
  "Every place that hydrates the key named `hydration`, and what uses it, up to `hops` away."
  [index hydration hops]
  (follow index (str ":hydrate/" hydration) hops))

;;;; Commands

(def ^:private default-hops 5)

(defn- test-file? [file]
  (boolean (re-find #"(^|/)test/" file)))

(defn- print-places! [places]
  (doseq [{:keys [hop kind file line in what]} (sort-by (juxt :hop (comp test-file? :file) :kind :file :line) (distinct places))]
    (println (str/join "\t" [hop (name kind) (str file ":" line) in what])))
  (flush))

(defn- run!*
  "Prints what `find-places` finds in the index for each of `names`, up to `hops` away. `pattern` is what a name has to
  look like, and `expected` says so."
  [{:keys [dir names hops], :or {dir ".", hops default-hops}} pattern expected find-places]
  (let [index (index/load-index! dir)]
    (doseq [full-name names]
      (when-not (re-find pattern full-name)
        (throw (ex-info (str full-name " is not " expected) {})))
      (let [places (find-places index (str/replace full-name #"^:" "") hops)]
        (when (empty? places)
          (binding [*out* *err*]
            (println (str "Nothing uses " full-name ". Check that the name is right and in full."))))
        (when (and (< 1 (long hops)) (some #(= hops (:hop %)) places))
          (binding [*out* *err*]
            (println (str "Stopped " hops " hops away from " full-name ". Give a larger --hops to go on."))))
        (when (next names)
          (println (str "# " full-name)))
        (print-places! places))))
  (shutdown-agents))

(defn var!
  "Prints what uses each var in `:names`, up to `:hops` away."
  [options]
  (run!* options #"^[^:/]+/.+$" "a var with its full namespace, as in metabase.events.core/publish-event!" var-usages))

(defn model!
  "Prints what reads, writes and hooks into each model in `:names`."
  [options]
  (run!* (assoc options :hops 1) #"^:model/.+$" "a model, as in :model/Card" (fn [index model _] (model-usages index model))))

(defn event!
  "Prints what publishes and handles each event in `:names`."
  [options]
  (run!* (assoc options :hops 1) #"^:event/.+$" "an event, as in :event/card-create"
         (fn [index event _] (event-usages index event))))

(defn schema!
  "Prints what uses each registered schema in `:names`, up to `:hops` away."
  [options]
  (run!* options #"^:(?!:|model/|event/).+/.+$" "a schema with its full namespace, as in :metabase.lib.schema/query"
         schema-usages))

(defn hydration!
  "Prints what hydrates each key in `:names`, up to `:hops` away."
  [options]
  (run!* options #"^:[^:/]+$" "a hydration key, as in :can_write" hydration-usages))
