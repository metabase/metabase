(ns dev.find-usages
  "Finds what a change to something in the backend can affect. It takes the full name of any of these:

  - a var, as `metabase.events.core/publish-event!`
  - a Toucan model, as `:model/Card`
  - an event, as `:event/card-create`
  - a registered Malli schema, as `:metabase.lib.schema/query`
  - a key that Toucan hydrates, as `:can_write`

  One walk goes through all of them, from each place to what is affected by the code around it:

  - what uses the vars that it defines, or the multimethod or the protocol that it implements
  - what uses the schema, or hydrates the key, that it defines
  - what uses the model that it is a hook of
  - what publishes the event that it handles, and what handles the event that it publishes"
  (:require
   [clojure.string :as str]
   [dev.find-usages.index :as index]))

;;;; Graph

(defn- inverted [links]
  (index/multimap (for [[k vs] links, v vs] [v k])))

(defn- enterprise-pairs
  "From the var of each `defenterprise` to the ones of the same name, which run in its place or it in theirs."
  [forms]
  (let [vars (into #{}
                   (comp (filter #(re-find #"/defenterprise(-schema)?$" (str (:macro %)))) (mapcat :names))
                   forms)]
    (into {}
          (for [[_ same] (group-by #(last (str/split % #"/" 2)) vars), v same]
            [v (remove #{v} same)]))))

(defn- var-name? [full-name]
  (not (str/starts-with? full-name ":")))

(defn- descendants-of
  "The names that start with `prefix` among `full-name` and what derives from it."
  [derived prefix full-name]
  (filter #(str/starts-with? % prefix) (index/closure derived full-name)))

(defn- affected-by-use
  "What a change to the code around a use of `full-name` affects because that use is of `kind`: names, and
  `[:publish event]` or `[:handle event]` for those uses of an event alone."
  [derived full-name kind]
  (case kind
    (:method :implement) (when (and (var-name? full-name) (not (index/publish? full-name)))
                           [full-name])
    :define              [full-name]
    :hook                (descendants-of derived ":model/" full-name)
    :handle              (map #(vector :publish %) (descendants-of derived ":event/" full-name))
    :publish             [[:handle full-name]]
    nil))

(defn- affected-by-form
  "From the place of a form in `forms` to the set of what a change to its code affects, as [[affected-by-use]] has it."
  [{:keys [forms uses derived]}]
  (let [by-form  (fn [pairs] (update-vals (index/multimap pairs) set))
        kinds    (distinct (for [[full-name uses] uses, [form _ kind] uses] [form full-name kind]))
        affected (by-form (concat (for [[form {:keys [names]}] (map-indexed vector forms), v names]
                                    [form v])
                                  (for [[form full-name kind] kinds, affected (affected-by-use derived full-name kind)]
                                    [form affected])))]
    ;; a method that nothing else is known of, as one of `t2/table-name` is, is as good as a hook
    (merge affected
           (by-form (for [[form full-name kind] kinds
                          :when                 (and (= kind :method) (not (affected form)))
                          model                 (descendants-of derived ":model/" full-name)]
                      [form model])))))

(defn graph
  "The [[index/index]] with what [[usages]] follows in it:

  - `:affected`, the [[affected-by-form]]
  - `:parents`, from a keyword to the ones that it derives
  - `:same`, from a name to the others that change with it: re-exports, the other half of a `defenterprise`, and the
    schema or hydration key that is defined along with a var"
  [{:keys [forms exports derived] :as found}]
  (let [affected (affected-by-form found)]
    (assoc found
           :affected affected
           :parents  (inverted derived)
           :same     (merge-with into
                                 exports
                                 (inverted exports)
                                 (enterprise-pairs forms)
                                 (index/multimap (for [affected (vals affected)
                                                       :let     [names (filter string? affected)]
                                                       v        (filter var-name? names)
                                                       kw       (remove var-name? names)]
                                                   [v kw]))))))

;;;; Walk

(defn- uses-of
  "The `[form line kind name]` uses of `full-name`. Those of a model or an event include the hooks and the methods for
  what it derives, and those of an event the places that publish a topic which is not written there."
  [{:keys [uses parents computed]} full-name]
  (concat (for [parent             (index/closure parents full-name)
                [form line kind]   (get uses parent)
                :when              (or (= parent full-name) (#{:hook :method :handle} kind))]
            [form line kind parent])
          (when (str/starts-with? full-name ":event/")
            (for [[form line] computed]
              [form line :maybe full-name]))))

(defn- uses-of-affected
  "The uses of one of the things in `:affected`, under every name that changes with it."
  [{:keys [same] :as linked} affected]
  (if (vector? affected)
    (let [[kind event] affected]
      (filter #(= kind (nth % 2)) (uses-of linked event)))
    (mapcat #(uses-of linked %) (index/closure same affected))))

(def ^:private last-kinds
  "The kinds of use that the walk does not go on from. Most say how the name does its work, so what they affect is the
  name itself. A `:maybe` is there for every event, and what it affects would be too."
  #{:method :implement :define :hook :handle :derive :maybe})

(defn- place [{:keys [forms]} hop [form line kind full-name]]
  (let [{:keys [file names label]} (nth forms form)]
    {:hop  hop
     :kind kind
     :file file
     :line line
     :in   (or (not-empty (str/join " " names)) label)
     :name full-name}))

(defn usages
  "The places that use one of `names`, and those that are affected by them in turn, up to `hops` away, or all for nil. A
  form is listed at the hop that reaches it first."
  [{:keys [affected] :as linked} names hops]
  (loop [hop 1, todo (distinct names), seen (set names), reached #{}, acc []]
    (if (or (empty? todo) (and hops (< (long hops) hop)))
      acc
      (let [found (distinct (mapcat #(uses-of-affected linked %) todo))
            fresh (remove (comp reached first) found)
            more  (into []
                        (comp (remove (fn [[_ _ kind]] (last-kinds kind)))
                              (mapcat (comp affected first))
                              (remove seen)
                              (distinct))
                        found)]
        (recur (inc hop)
               more
               (into seen more)
               (into reached (map first) fresh)
               (into acc (map #(place linked hop %)) fresh))))))

;;;; Command

(def ^:private default-hops 3)

(defn- check-full-name [full-name]
  (when-not (re-find #"^(:[^:/]+(/.+)?|[^:/]+/.+)$" full-name)
    (throw (ex-info (str full-name " is not a full name, as metabase.events.core/publish-event!, :model/Card,"
                         " :event/card-create, :metabase.lib.schema/query and :can_write are")
                    {}))))

(defn- test-file? [file]
  (boolean (re-find #"(^|/)test/" file)))

(defn- print-places
  "Prints a line for each of `places`, the nearest first, with tab-separated columns: how many hops it is away from the
  nearest of the names, the kind of use, `file:line`, the var that it is in or the first line of a form that defines
  none, and the name that is used there."
  [places]
  (doseq [{:keys [hop kind file line in], full-name :name}
          (sort-by (juxt :hop (comp test-file? :file) :kind :file :line) places)]
    (println (str/join "\t" [hop (name kind) (str file ":" line) in full-name])))
  (flush))

(defn print-usages
  "Prints the places that a change to any of `:names` can affect, up to `:hops` away."
  [{:keys [dir names hops], :or {dir "."}}]
  (run! check-full-name names)
  (let [linked (graph (index/written-index dir))
        places (distinct (usages linked names (or hops default-hops)))]
    (binding [*out* *err*]
      (doseq [full-name names, :when (empty? (usages linked [full-name] 1))]
        (println (str "Nothing uses " full-name ". Check that the name is right and in full.")))
      (when (and (not hops) (some #(= default-hops (:hop %)) places))
        (println (str "Stopped after " default-hops " hops. Give a larger --hops to go on."))))
    (print-places places)))
