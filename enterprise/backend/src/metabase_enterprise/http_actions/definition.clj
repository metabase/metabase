(ns metabase-enterprise.http-actions.definition
  "The problems of the definitions of HTTP actions: of an `http_action` and of the columns around it. Every check
  answers a sequence of `[path message]`, and [[errors]] folds one into the `:errors` of a refusal."
  (:require
   [clojure.string :as str]
   [malli.error :as me]
   [metabase-enterprise.http-actions.parameter :as parameter]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn- path-key
  "The key in the `:errors` of a refusal of `path`, keys and indexes into an Action: `:http_action.parameters[0].slug`."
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

(defn errors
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

(defn definition-key
  "The column that holds the definition of the HTTP `action`."
  [action]
  (if (= :http_action (keyword (:type action))) :http_action :http_action_provider))

;;; ------------------------------------------------ http_action ---------------------------------------------------

(defn- undeclared-problems
  "The problem at `path` of the placeholders of namespace `ns-name` that `used` names and `declared` doesn't, nil when
  there are none; `declared` is the list named `list-name`."
  [path ns-name used declared list-name]
  (when-let [undeclared (seq (sort (remove (set declared) used)))]
    [[path (tru "These placeholders aren''t declared in {0}: {1}."
                list-name
                (str/join ", " (map #(str "{{" ns-name "." % "}}") undeclared)))]]))

(defn- url-query-names
  "The names in the literal query string of the URL template `url`."
  [url]
  (if-let [[_ query-string] (re-find #"\?([^#]*)" url)]
    (into #{} (map #(first (str/split % #"=" 2))) (str/split query-string #"&"))
    #{}))

(defn- repeated
  "The values that `values` holds more than once, sorted and joined, or nil."
  [values]
  (when-let [twice (seq (for [[v n] (frequencies values) :when (< 1 n)] v))]
    (str/join ", " (sort twice))))

(defn- http-action-problems
  "The problems of `definition`, an `http_action` definition that its schema accepts, `path` leading to `definition`."
  [path {:keys [parameters secrets env request]}]
  (let [at            #(into path %&)
        ;; nil when a template doesn't parse, which `request-template-errors` reports
        names         (http-request/template-names request)
        slugs         (map :slug parameters)
        both-in-query (seq (filter (url-query-names (:url request)) (map u/qualified-name (keys (:query request)))))]
    (concat
     (for [[error-path message] (http-request/request-template-errors request)]
       [(into (at :request) error-path) message])
     (when-let [twice (repeated slugs)]
       [[(at :parameters) (tru "Each parameter needs its own slug: {0}." twice)]])
     (mapcat (fn [i p] (parameter/parameter-problems (at :parameters i) p)) (range) parameters)
     (undeclared-problems (at :parameters) "params" (:params names) slugs "parameters")
     (undeclared-problems (at :secrets) "secrets" (:secrets names) secrets "secrets")
     (undeclared-problems (at :env) "env" (:env names) env "env")
     (when (seq (:config names))
       [[(at :request) (tru "Only a template uses {0} placeholders." "{{config.*}}")]])
     (when both-in-query
       [[(at :request :query) (tru "The URL''s query string already has {0}." (str/join ", " (sort both-in-query)))]]))))

(defn own-problems
  "The problems of `definition` as the definition of an `http_action`, `path` leading to it."
  [path definition]
  (or (seq (schema-problems ::http-actions.schema/http-action definition path))
      (http-action-problems path definition)))

(defn column-problems
  "The problems of the HTTP `action`'s name and of the columns that it has but leaves empty, and of the definition of
  the other type that it has."
  [action]
  (let [computed  (tru "An HTTP action computes its parameters from its definition.")
        own-key   (definition-key action)
        other-key (if (= :http_action own-key) :http_action_provider :http_action)]
    (concat
     (schema-problems ::http-actions.schema/http-action.identifier (:name action) [:name])
     (for [[k message] {:model_id               (tru "An HTTP action has no model.")
                        :public_uuid            (tru "An HTTP action can''t be made public.")
                        :parameters             computed
                        :parameter_mappings     computed
                        :visualization_settings computed}
           :when       (some? (get action k))]
       [[k] message])
     (when (some? (get action other-key))
       [[[other-key] (tru "An action of type {0} has no {1}." (u/qualified-name (:type action)) (name other-key))]]))))
