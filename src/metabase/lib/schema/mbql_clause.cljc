(ns metabase.lib.schema.mbql-clause
  (:refer-clojure :exclude [every?])
  (:require
   [malli.core :as mc]
   [metabase.lib.schema.common :as common]
   [metabase.lib.schema.expression :as expression]
   [metabase.types.core]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.performance :refer [every?]]))

(comment metabase.types.core/keep-me)

(defonce ^:private ^{:doc "Set of all registered MBQL clause tags e.g. #{:starts-with}"} tag-registry
  (atom (sorted-set)))

(defn tag->registered-schema-name
  "Given an MBQL clause tag like `:starts-with`, return the name of the schema we'll register for it, e.g.
  `:mbql.clause/starts-with`."
  [tag]
  (if (qualified-keyword? tag)
    tag
    (keyword "mbql.clause" (name tag))))

(defn registered-tags
  "Snapshot of every MBQL clause tag currently registered via [[define-mbql-clause]]
  (e.g. `#{:starts-with :sum :count …}`). Returns a sorted set so iteration order is
  deterministic."
  []
  @tag-registry)

(mr/def ::schema-form
  "A Malli schema, in its unparsed (vector/keyword/registry-name) form."
  [:fn
   {:description "a malli schema form"}
   #(or (keyword? %) (mc/schema? %) (and (vector? %) (keyword? (first %))))])

(mu/defn- mbql-clause-tag :- [:maybe :keyword]
  "If `x` is a (possibly not-yet-normalized) MBQL clause, return its `tag`."
  [x :- ::common/clause-tag-candidate]
  (when (and (sequential? x)
             ((some-fn keyword? string?) (first x)))
    (keyword (first x))))

(defn- valid-namespaced-clause?
  "Whether `x` is a valid clause with a registered namespaced tag, such as one that a driver defines for its own use."
  [x]
  (let [tag (mbql-clause-tag x)]
    (and (qualified-keyword? tag)
         (contains? @tag-registry tag)
         (mr/validate (tag->registered-schema-name tag) x))))

(def ^:private namespaced-clause-schema
  [:fn {:error/message "not a known MBQL clause", :json-schema {:not {}}} valid-namespaced-clause?])

(defn- clause-schema
  "Build the schema for `::clause`, a `:multi` schema that maps MBQL clause tag -> the schema
  in global schema registry in [[metabase.util.malli.registry/registry]]."
  []
  (into [:multi
         {:dispatch common/mbql-clause-tag
          :error/fn (fn [{:keys [value]} _]
                      (if-let [tag (mbql-clause-tag value)]
                        (str "Invalid " tag " clause: " (pr-str value))
                        "not an MBQL clause"))
          :decode/normalize (fn [x]
                              (when-let [tag (mbql-clause-tag x)]
                                (into [tag] (rest x))))}
         ;; looked up when a clause is checked, so that a driver that is loaded later doesn't change this schema
         [::mc/default namespaced-clause-schema]]
        (map (fn [tag]
               [tag [:ref (tag->registered-schema-name tag)]]))
        (remove qualified-keyword? @tag-registry)))

(defonce ^:private ^{:doc "Whether all clauses with a tag without a namespace are defined."} complete?
  (atom false))

(defn- update-clause-schema! []
  (let [register! (if @complete? mr/register! mr/redefine!)]
    (register! ::clause (clause-schema))))

(defn complete-clause-schema!
  "Call this when all namespaces that define the clauses of MBQL are loaded. After that, only a clause with a namespaced
  tag can be added, since a new tag without a namespace would redefine `::clause`."
  []
  (reset! complete? true))

;;; create an initial empty definition of `::clause`
(update-clause-schema!)

;;; whenever a tag without a namespace is added to [[tag-registry]], update the `::clause` schema.
(add-watch tag-registry
           ::update-schemas
           (fn [_key _ref old-tags new-tags]
             (when (not= (remove qualified-keyword? old-tags) (remove qualified-keyword? new-tags))
               (update-clause-schema!))))

(mu/defn define-mbql-clause
  "Register the `schema` for an MBQL clause with `tag` keyword, and update the `:metabase.lib.schema.mbql-clause/clause`
  so it knows about this clause. Code that is loaded after [[metabase.lib.schema]], such as a driver, must use a
  namespaced `tag`: see [[complete-clause-schema!]]. Optionally specify the [[expression/type-of]] that this clause
  returns, inline, if the clause always returns a certain type; otherwise you can implement [[expression/type-of]]
  separately.

  (define-mbql-clause :is-null :- :type/Boolean
    [:tuple
     [:= :is-null]
     ::common/options
     [:ref :metabase.lib.schema.expression/expression]])"
  ([tag :- keyword?
    schema :- ::schema-form]
   (let [schema-name (tag->registered-schema-name tag)]
     (mr/def schema-name schema)
     ;; only need to update the registry and calculated schemas if this is the very first time we're defining this
     ;; clause. Otherwise since they're wrapped in `:ref` we don't need to recalculate them. This way we can avoid tons
     ;; of pointless recalculations every time we reload a namespace.
     (when-not (contains? @tag-registry tag)
       (swap! tag-registry conj tag)))
   nil)

  ([tag         :- keyword?
    _arrow      :- [:= :-]
    return-type :- ::expression/base-type
    schema      :- ::schema-form]
   (define-mbql-clause tag schema)
   (defmethod expression/type-of-method tag
     [_clause]
     return-type)
   nil))

(defn- normalize-clause [x]
  (when (sequential? x)
    ;; Coerce non-vector sequentials (e.g. LazySeqs from `json/decode+kw`) to vectors so downstream
    ;; `:tuple` schemas match.
    (let [x (if (vector? x) x (vec x))]
      (if ((some-fn map? nil?) (second x))
        x
        (into [(first x) {}] (rest x))))))

;;; TODO: Support options more nicely - [[tuple-clause-schema]] can override the options schema, but
;;; [[catn-clause-schema]] cannot, so a variable-length clause with options of its own has to write its schema by hand.
;;; See for example the inclusion of `::string-filter-options` in [[metabase.lib.schema.filter]].

(defn catn-clause-schema
  "Helper intended for use with [[define-mbql-clause]]. Create an MBQL clause schema with `:catn`. Use this for clauses
  with variable length. For clauses with fixed argument length, use [[tuple-clause-schema]] instead, since that gives
  slight better error messages and doesn't love to complain about 'potentially recursive seqexes' when you forget to
  wrap args in `:schema`."
  [tag & args]
  {:pre [(simple-keyword? tag)
         (every? vector? args)
         (every? keyword? (map first args))]}
  [:schema
   (into [:catn
          {:error/message    (str "Valid " tag " clause")
           :decode/normalize normalize-clause}
          [:tag [:= {:decode/normalize common/normalize-keyword} tag]]
          [:options [:schema [:ref ::common/options]]]]
         args)])

(defn tuple-clause-schema
  "Helper intended for use with [[define-mbql-clause]]. Create a clause schema with `:tuple`. Use this for fixed-length
  MBQL clause schemas. Use [[catn-clause-schema]] for variable-length schemas.

  A map `{:options <schema>}` before the argument schemas replaces `::common/options` as the schema for the options
  map, for clauses with their own options, e.g. `[:merge ::common/options ::my-clause-options]`."
  [tag & args]
  {:pre [(simple-keyword? tag)]}
  (let [[{options-schema :options} args] (if (map? (first args))
                                           [(first args) (rest args)]
                                           [nil args])]
    (into [:tuple
           {:error/message    (str "Valid " tag " clause")
            :decode/normalize normalize-clause}
           [:= {:decode/normalize common/normalize-keyword} tag]
           (if options-schema
             [:schema options-schema]
             [:ref ::common/options])]
          args)))

;;;; Even more convenient functions!

(defn define-mbql-clause-with-schema-fn
  "Helper. Combines [[define-mbql-clause]] and the result of applying `schema-fn` to `tag` and `args`."
  [schema-fn tag & args]
  (let [[return-type & args] (if (= (first args) :-)
                               (cons (second args) (drop 2 args))
                               (cons nil args))
        schema               (apply schema-fn tag args)]
    (if return-type
      (define-mbql-clause tag :- return-type schema)
      (define-mbql-clause tag schema))))

(defn define-tuple-mbql-clause
  "Helper. Combines [[define-mbql-clause]] and [[tuple-clause-schema]]."
  [tag & args]
  (apply define-mbql-clause-with-schema-fn tuple-clause-schema tag args))

(defn define-catn-mbql-clause
  "Helper. Combines [[define-mbql-clause]] and [[catn-clause-schema]]."
  [tag & args]
  (apply define-mbql-clause-with-schema-fn catn-clause-schema tag args))

(defn resolve-schema
  "For REPL/test usage: get the definition of the schema associated with an MBQL clause tag."
  [tag]
  (mr/resolve-schema (tag->registered-schema-name tag)))
