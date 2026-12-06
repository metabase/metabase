(ns metabase-enterprise.http-actions.providers
  "The providers of the templates that actions of type `http_action_provider` use, which Metabase ships in
  `enterprise/backend/src/metabase_enterprise/http_actions/providers/<id>.yaml`. [[metabase-enterprise.http-actions.definition/provider-errors]] checks them in a unit
  test, so that a broken one fails CI rather than an instance."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase.util.malli :as mu]
   [metabase.util.yaml :as yaml]))

(set! *warn-on-reflection* true)

(def ^:private providers-dir "metabase_enterprise/http_actions/providers")

(def ^:private providers
  (delay
    (->> (yaml/load-dir providers-dir #(mu/validate-throw ::http-actions.schema/provider %))
         (sort-by :id)
         vec)))

(def ^:redef extra-providers
  "Providers that only a test adds to the shipped ones, by redefining this var so that a request thread sees them too."
  [])

(mu/defn all :- [:sequential ::http-actions.schema/provider]
  "Every provider, by id."
  []
  (if (seq extra-providers)
    (vec (sort-by :id (concat @providers extra-providers)))
    @providers))

(mu/defn provider :- [:maybe ::http-actions.schema/provider]
  "The provider with `provider-id`, or nil."
  [provider-id :- :string]
  (some #(when (= provider-id (:id %)) %) (all)))

(mu/defn template :- [:maybe ::http-actions.schema/provider.template]
  "The template that `template-ref`, `provider/template` as an action of type `http_action_provider` names it, refers
  to, or nil."
  [template-ref :- :string]
  (let [[provider-id template-id & more] (str/split template-ref #"/" -1)]
    (when (and template-id (empty? more))
      (some #(when (= template-id (:id %)) %) (:templates (provider provider-id))))))
