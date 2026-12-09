(ns metabase-enterprise.http-actions.definition
  "The problems of the definitions of HTTP actions: of an `http_action` as stored, of what it runs once merged with its
  service, and of the columns around it. Every check answers a sequence of `[path message]`, and [[errors]] folds one
  into the `:errors` of a refusal."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.http-actions.parameter :as parameter]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.util.i18n :refer [tru]]))

(set! *warn-on-reflection* true)

(def errors
  "The `:errors` of a refusal for `problems`, `[path message]`, by the key of each path."
  http-request/problem-errors)

(def schema-problems
  "The problems of `value` against `schema`, `path` leading to `value`."
  http-request/schema-problems)

;;; ------------------------------------------------ http_action ---------------------------------------------------

(defn- undeclared-problems
  "The problem at `path` of the `{{params.*}}` placeholders that `used` names and `slugs` doesn't, nil when there are
  none."
  [path used slugs]
  (when-let [undeclared (seq (sort (remove (set slugs) used)))]
    [[path (tru "These placeholders aren''t declared in {0}: {1}."
                "parameters"
                (str/join ", " (map #(str "{{params." % "}}") undeclared)))]]))

(defn- repeated
  "The values that `values` holds more than once, sorted and joined, or nil."
  [values]
  (when-let [twice (seq (for [[v n] (frequencies values) :when (< 1 n)] v))]
    (str/join ", " (sort twice))))

(defn- action-path
  "The path in the action of a problem at `error-path` in the request of its effective definition: the URL is the
  service's and the action's path, and only the action's path can make it wrong."
  [error-path]
  (if (= [:url] error-path) [:path] error-path))

(defn effective-problems
  "The problems of `definition`, the effective definition of an HTTP action, its definition merged with its service's,
  each at the path in the action's definition, `path` leading to it."
  [path {:keys [parameters request response]}]
  (let [at    #(into path %&)
        ;; nil when a template doesn't parse, which `request-template-errors` reports
        names (http-request/template-names request)
        slugs (map :slug parameters)]
    (concat
     (for [[error-path message] (http-request/request-template-errors request)]
       [(into (at :request) (action-path error-path)) message])
     (when-let [twice (repeated slugs)]
       [[(at :parameters) (tru "Each parameter needs its own slug: {0}." twice)]])
     (mapcat (fn [i p] (parameter/parameter-problems (at :parameters i) p)) (range) parameters)
     (undeclared-problems (at :parameters) (:params names) slugs)
     (when-let [message (and (:cache response) (http-request/write-reason request names))]
       [[(at :response :cache) (str message " " (tru "Set the action''s cache to false to keep no result."))]]))))

(defn- secret-problems
  "The problem of each part of `request`, the request of a stored `http_action` at `path`, that names a secret, but
  its headers: an upstream can keep a path, a query or a body where others read it, and a git author could write an
  action that has it keep a secret the author doesn't know."
  [path {request-path :path :as request}]
  (for [[k part] [[:path {:url (str "/" request-path)}]
                  [:query (select-keys request [:query])]
                  [:body (select-keys request [:body])]]
        :when   (some? (get request k))
        :let    [secrets (:secrets (http-request/template-names (merge {:method "POST" :url "/"} part)))]
        :when   (seq secrets)]
    [(conj path :request k)
     (tru "Only a header can send a secret: {0}." (str/join ", " (map #(str "{{secrets." % "}}") (sort secrets))))]))

(defn own-problems
  "The problems of `definition` as the stored definition of an `http_action`, apart from its service: what its schema
  refuses, else a secret its request names but in a header, `path` leading to it."
  [path definition]
  (or (seq (schema-problems ::http-actions.schema/http-action definition path))
      (secret-problems path (:request definition))))

(defn column-problems
  "The problems of the HTTP `action`'s name and of the columns that it has but leaves empty."
  [action]
  (let [computed (tru "An HTTP action computes its parameters from its definition.")]
    (concat
     (schema-problems ::http-actions.schema/http-action.identifier (:name action) [:name])
     (for [[k message] {:model_id               (tru "An HTTP action has no model.")
                        :public_uuid            (tru "An HTTP action can''t be made public.")
                        :parameters             computed
                        :parameter_mappings     computed
                        :visualization_settings computed}
           :when       (some? (get action k))]
       [[k] message]))))
