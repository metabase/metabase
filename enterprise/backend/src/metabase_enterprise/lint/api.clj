(ns metabase-enterprise.lint.api
  "`/api/ee/lint`: the errors the dependency analysis finds in the instance's content, and the content no saved test
  covers, as a report for an agent or CI step."
  (:require
   [metabase-enterprise.data-testing.core :as data-testing]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.dependencies.findings :as deps.findings]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.api.util.handlers :as handlers]
   [metabase.lib.schema.validate :as lib.schema.validate]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :as setting]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mr/def ::severity
  [:enum :error :warning])

(mr/def ::rule
  [:map {:closed true}
   [:severity    ::severity]
   [:description :string]])

(mr/def ::rule-id
  [:or ::lib.schema.validate/validate-error-type [:= :no-tests]])

;; `validation-exception-error` has severity `:error`: an entity the analysis couldn't check must not pass.
(def ^:private rules
  "One rule per analysis error type, and one for content no saved test covers."
  {:missing-column             {:severity    :error
                                :description "A query reads a column its source does not have."}
   :missing-table-alias        {:severity    :error
                                :description "Native SQL names a table that matches no table Metabase knows."}
   :missing-table              {:severity    :error
                                :description "A query reads a table that no longer exists."}
   :missing-card               {:severity    :error
                                :description "A query reads a card that no longer exists."}
   :duplicate-column           {:severity    :error
                                :description "A query returns two columns with the same name."}
   :syntax-error               {:severity    :error
                                :description "Native SQL does not parse."}
   :validation-exception-error {:severity    :error
                                :description "Metabase could not check the entity."}
   ;; a native query whose required parameter has no default can't be tested, but is still reported
   :no-tests                   {:severity    :warning
                                :description "A transform, model, metric or segment has no tests."}})

(mr/def ::result
  "One error or warning; `entity_id` keys into `entities`."
  [:map {:closed true}
   [:ruleId    ::rule-id]
   [:entity_id :string]
   [:message   :string]
   [:detail    [:maybe :string]]
   [:cause     [:maybe ::deps.findings/cause]]])

(mr/def ::entity
  "An entity a result names, keyed by its serialization `entity_id`."
  [:map {:closed true}
   [:id   ms/PositiveInt]
   [:type [:or ::deps.findings/analyzed-type ::data-testing.schema/test-type]]
   [:data [:map {:closed true}
           [:name          :string]
           [:collection_id [:maybe ms/PositiveInt]]]]])

(mr/def ::report
  [:map {:closed true}
   [:status   [:enum :passed :failed]]
   [:summary  [:map {:closed true}
               [:errors   nat-int?]
               [:warnings nat-int?]
               [:entities nat-int?]]]
   [:entities [:map-of :string ::entity]]
   [:rules    [:map-of ::rule-id ::rule]]
   [:results  [:sequential ::result]]])

(mu/defn- cause-text :- :string
  "How a message names `cause`: by name, or by id when the entity no longer exists."
  [{:keys [type id], entity-name :name} :- ::deps.findings/cause]
  (if entity-name
    (str (name type) " \"" entity-name "\"")
    (str (name type) " " id)))

(mu/defn- message :- :string
  "A sentence for one error, from its type, detail and cause."
  [{:keys [type detail cause]} :- ::deps.findings/error]
  (case type
    :missing-column
    (if cause
      (str "Column " detail " is not on " (cause-text cause) (when-not (:name cause) " (deleted)"))
      (str "Column " detail " is not on any source the query reads"))

    :missing-table-alias
    (str "Native SQL reads " detail ", which no known table matches")

    :missing-table
    (if cause
      (str "The query reads " (cause-text cause) ", which no longer exists")
      "The query reads a table that no longer exists")

    :missing-card
    (if cause
      (str "The query reads " (cause-text cause) ", which no longer exists")
      "The query reads a card that no longer exists")

    :duplicate-column
    (str "The query returns column " detail " more than once")

    :syntax-error
    (if detail
      (str "Native SQL does not parse: " detail)
      "Native SQL does not parse")

    :validation-exception-error
    (if detail
      (str "Metabase could not check this entity: " detail)
      "Metabase could not check this entity")))

(mu/defn- result :- ::result
  [entity :- ::deps.findings/failed-entity
   error  :- ::deps.findings/error]
  {:ruleId    (:type error)
   :entity_id (:entity_id entity)
   :message   (message error)
   :detail    (:detail error)
   :cause     (:cause error)})

(mu/defn- untested-result :- ::result
  [{:keys [type entity_id]} :- ::data-testing/untested-subject]
  {:ruleId    :no-tests
   :entity_id entity_id
   :message   (str "The " (name type) " has no tests")
   :detail    nil
   :cause     nil})

(mu/defn- entity :- [:tuple :string ::entity]
  [{:keys [entity_id id type collection_id], entity-name :name} :- [:map
                                                                    [:entity_id :string]
                                                                    [:id ms/PositiveInt]
                                                                    [:type :keyword]
                                                                    [:name :string]
                                                                    [:collection_id [:maybe ms/PositiveInt]]]]
  [entity_id {:id   id
              :type type
              :data {:name entity-name :collection_id collection_id}}])

(mu/defn- report :- ::report
  "`summary.entities` counts the entities with at least one result."
  [failed   :- [:sequential ::deps.findings/failed-entity]
   untested :- [:sequential ::data-testing/untested-subject]]
  (let [results  (into (vec (for [entity failed, error (:errors entity)] (result entity error)))
                       (map untested-result)
                       untested)
        counts   (frequencies (map #(get-in rules [(:ruleId %) :severity]) results))
        entities (into {} (map entity) (concat failed untested))]
    {:status   (if (:error counts) :failed :passed)
     :summary  {:errors   (:error counts 0)
                :warnings (:warning counts 0)
                :entities (count entities)}
     :entities entities
     :rules    (select-keys rules (map :ruleId results))
     :results  results}))

(api.macros/defendpoint :post "/" :- ::report
  "Lint report of the instance's cards, transforms and segments, for superusers, leaving out archived and
  Metabase-managed content. Each entry of `results` is one error the query analysis found, with its rule and, when
  traced, the entity that caused it, or, with the transforms testing feature, a warning for a testable entity with no
  saved test. Pending analysis runs first. With `synced_only`, the report covers only the content remote sync syncs;
  it fails with a 400 when remote sync is off. Fails with a 503 when the analysis can't run: a job is disabled or
  Metabase is in read-only mode."
  [_route-params
   _query-params
   {synced-only? :synced_only} :- [:maybe [:map {:closed true}
                                           [:synced_only {:optional true} :boolean]]]]
  (api/check-superuser)
  (when synced-only?
    (api/check-400 (setting/get :remote-sync-enabled) (tru "synced_only requires remote sync to be enabled.")))
  (let [opts {:synced-only? (boolean synced-only?)}]
    (deps.findings/drain-pending! opts)
    (report (deps.findings/failed-entities opts)
            (if (premium-features/has-feature? :transforms-testing)
              (data-testing/untested-subjects opts)
              []))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/lint` routes."
  (handlers/routes
   (api.macros/ns-handler *ns* +auth)))
