(ns metabase-enterprise.http-actions.parameter
  "The typed parameters of HTTP actions: checking a value against its parameter, the problems of a parameter itself,
  the parameters computed from a definition, and the values of a call."
  (:require
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util :as u]
   [metabase.util.humanization :as u.humanization]
   [metabase.util.i18n :refer [tru]]))

(set! *warn-on-reflection* true)

(defn parameter-problems
  "The problems, `[path message]`, of the typed `parameter` at `path` that its schema doesn't check: hidden without a
  `default`, which leaves it no value."
  [path {:keys [hidden] :as parameter}]
  (when (and hidden (not (contains? parameter :default)))
    [[path (tru "A hidden parameter needs a default.")]]))

(defenterprise computed-parameters
  "The `:parameters` of an Action with the `http_action` definition `http-action-map`: one for each typed parameter that
  isn't hidden, its id the slug, its name the slug humanized by default, an enum taking its values from a static list."
  :feature :data-apps
  [{:keys [parameters]}]
  (into []
        (comp (remove :hidden)
              (map (fn [{:keys [slug required values] param-type :type param-name :name}]
                     (let [value-type (u/qualified-name param-type)]
                       (cond-> {:id       slug
                                :slug     slug
                                :name     (or param-name (u.humanization/name->human-readable-name :simple slug))
                                :type     (:mb (http-actions.schema/parameter-types value-type))
                                :target   [:variable [:template-tag slug]]
                                :required (boolean required)}
                         (= "enum" value-type) (assoc :values_source_type   :static-list
                                                      :values_source_config {:values values}))))))
        parameters))
