(ns metabase.actions.providers
  "The providers of the templates that actions of type `http_action_provider` use, which Metabase ships in
  `resources/metabase/actions/providers/<id>.yaml`. [[metabase.actions.http/provider-errors]] checks them in a unit
  test, so that a broken one fails CI rather than an instance."
  (:require
   [clojure.string :as str]
   [metabase.actions.schema :as actions.schema]
   [metabase.util.malli :as mu]
   [metabase.util.yaml :as yaml]))

(set! *warn-on-reflection* true)

(def ^:private providers-dir "metabase/actions/providers")

(def ^:private providers
  (delay
    (->> (yaml/load-dir providers-dir #(mu/validate-throw ::actions.schema/provider %))
         (sort-by :id)
         vec)))

(mu/defn all :- [:sequential ::actions.schema/provider]
  "Every provider, by id."
  []
  @providers)

(mu/defn provider :- [:maybe ::actions.schema/provider]
  "The provider with `provider-id`, or nil."
  [provider-id :- :string]
  (some #(when (= provider-id (:id %)) %) (all)))

(mu/defn template :- [:maybe ::actions.schema/provider.template]
  "The template that `template-ref`, `provider/template` as an action of type `http_action_provider` names it, refers
  to, or nil."
  [template-ref :- :string]
  (let [[provider-id template-id & more] (str/split template-ref #"/" -1)]
    (when (and template-id (empty? more))
      (some #(when (= template-id (:id %)) %) (:templates (provider provider-id))))))
