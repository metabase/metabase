(ns metabase-enterprise.http-request.problems
  "The problems of a definition, each `[path message]`, and the `:errors` of a refusal that folds them by path."
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [malli.error :as me]
   [malli.transform :as mtx]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn- path-key
  "The key in the `:errors` of a refusal of `path`, keys and indexes: `:http_action.parameters[0].slug`."
  [path]
  (keyword (reduce (fn [s k]
                     (if (integer? k)
                       (str s "[" k "]")
                       (str s (when (seq s) ".") (u/qualified-name k))))
                   ""
                   path)))

(defn- sentence
  "`message` capitalized and ending in a period, as Malli's messages don't."
  [message]
  (cond-> (u/capitalize-first-char message)
    (not (str/ends-with? message ".")) (str ".")))

(defn problem-errors
  "The `:errors` of a refusal for `problems`, `[path message]`, by the key of each path. Messages of one key are joined
  as sentences, with a space, as when a value fails each schema of an `:or`."
  [problems]
  (reduce (fn [m [path message]]
            (update m (path-key path) #(if % (str (sentence %) " " (sentence message)) message)))
          {}
          problems))

(defn schema-problems
  "The problems of `value` against `schema`, `path` leading to `value`."
  [schema value path]
  (for [error (:errors (mr/explain schema value))]
    [(into path (:in error)) (me/error-message error)]))

(def ^:private undeclared-keys-remover
  ;; only the maps that refuse a key they don't declare; Malli's strip-extra-keys transformer would also drop the
  ;; entries of a `:map-of`, such as headers, whose value is wrong, which the check must still refuse
  (mtx/transformer
   {:decoders {:map {:compile (fn [schema _]
                                (when (:closed (mc/properties schema))
                                  (let [ks (set (mc/explicit-keys schema))]
                                    {:enter #(cond-> % (map? %) (select-keys ks))})))}}}))

(defn without-undeclared-keys
  "`value` without the keys of the maps of `schema` that refuse a key they don't declare, at any depth, which an import
  drops as it drops the keys any entity's spec doesn't read."
  [schema value]
  (mc/decode schema value undeclared-keys-remover))

(defn refusal
  "A 400 for `problems`, with their [[problem-errors]] as `:errors` and `message` followed by them, as one line."
  [message problems]
  (let [errors (problem-errors problems)]
    (ex-info (str message " " (str/join "; " (for [[k problem] (sort-by key errors)]
                                               (str (u/qualified-name k) ": " problem))))
             {:status-code 400 :errors errors})))
