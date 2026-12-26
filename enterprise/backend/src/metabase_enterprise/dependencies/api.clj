(ns metabase-enterprise.dependencies.api
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [metabase-enterprise.data-testing.core :as data-testing]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.dependency-types :as deps.dependency-types]
   [metabase-enterprise.dependencies.models.analysis-finding-error :as analysis-finding-error]
   [metabase-enterprise.dependencies.models.dependency :as dependency]
   [metabase-enterprise.dependencies.models.dependency-status :as deps.dependency-status]
   [metabase-enterprise.dependencies.schema :as deps.schema]
   [metabase-enterprise.dependencies.task.dependency :as task.dependency]
   [metabase-enterprise.sandbox.schema]
   [metabase.actions.schema :as actions.schema]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.api.util.handlers :as handlers]
   [metabase.collections.models.collection.root :as collection.root]
   [metabase.dependencies.core :as dependencies]
   [metabase.documents.schema :as documents.schema]
   [metabase.graph.core :as graph]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.validate :as lib.schema.validate]
   [metabase.measures.schema]
   [metabase.native-query-snippets.schema]
   [metabase.premium-features.core :as premium-features]
   [metabase.queries.schema :as queries.schema]
   [metabase.request.core :as request]
   [metabase.revisions.core :as revisions]
   [metabase.segments.schema]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(def ^:private entity-keys
  {:table          [:name :description :display_name :db_id :db :schema :fields :transform
                    :owner :owner_user_id :owner_email]
   :card           [:name :type :display :database_id :view_count :query_type
                    :created_at :creator :creator_id :description
                    :result_metadata :last-edit-info
                    :collection :collection_id :dashboard :dashboard_id :document :document_id]
   :snippet        [:name :description :created_at :creator :creator_id :collection :collection_id]
   :transform      [:name :description :creator :table :last_run
                    :owner :owner_user_id :owner_email]
   :dashboard      [:name :description :view_count
                    :created_at :creator :creator_id :last-edit-info
                    :collection :collection_id
                    :moderation_reviews]
   :document       [:name :description :view_count
                    :created_at :creator
                    :collection :collection_id]
   :sandbox        [:table :table_id]
   :segment        [:name :description :created_at :creator :creator_id :table :table_id]
   :measure        [:name :description :created_at :creator :creator_id :table :table_id]
   :action         [:name :description :type :model_id :parameters :created_at :creator :creator_id
                    :collection :collection_id]
   :data-app       [:slug :name :description :created_at]
   :transform-test [:name :description :created_at :creator :creator_id :last_run :transform_id :transform]
   :card-test      [:name :description :created_at :creator :creator_id :last_run :card_id :card]
   :segment-test   [:name :description :created_at :creator :creator_id :last_run :segment_id :segment]
   :measure-test   [:name :description :created_at :creator :creator_id :last_run :measure_id :measure]
   :action-test    [:name :description :created_at :creator :creator_id :last_run :action_id :action]
   :test-fixture   [:name :created_at :creator :creator_id]})

(mr/def ::data-value
  :metabase.util.malli/value)

(mu/defn- format-subentity :- ::data-value
  "`entity` slimmed to the keys the response shows when it is a hydrated Collection, Dashboard, or Document."
  [entity :- ::data-value]
  (case (t2/model entity)
    :model/Collection (select-keys entity [:id :name :authority_level :is_personal :namespace :location :type])
    :model/Dashboard  (select-keys entity [:id :name])
    :model/Document   (select-keys entity [:id :name])
    entity))

(mr/def ::usages
  [:map-of
   [:enum :table :snippet :transform :dashboard :document :sandbox :segment :question :model :metric :measure :action
    :data-app :transform-test :question-test :model-test :metric-test :segment-test :measure-test :action-test
    :test-fixture]
   ::deps.dependency-types/entity-id])

(mr/def ::dependent-error
  "One entry of `::base-entity`'s `:dependents_errors`: the raw AnalysisFindingError row `node-downstream-errors` keeps,
  so that callers can tell which downstream entity each error belongs to."
  ::analysis-finding-error/analysis-finding-error)

(mr/def ::nodes-by-type
  "Entity ids grouped by entity type."
  [:map-of ::deps.dependency-types/dependency-types [:sequential ::deps.dependency-types/entity-id]])

(mr/def ::node->usages
  "The dependent counts of each node."
  [:map-of ::deps.schema/node ::usages])

(mr/def ::node->errors
  "The errors of each node."
  [:map-of ::deps.schema/node [:set ::dependent-error]])

(mr/def ::base-entity
  [:map
   [:id                pos-int?]
   [:type              :keyword]
   [:data              [:map]]
   [:dependents_count  [:maybe [:ref ::usages]]]
   [:dependents_errors {:optional true} [:set [:ref ::dependent-error]]]])

(mu/defn- fields-for :- [:cat [:= :map] [:* [:tuple :keyword [:map {:closed true} [:optional [:= true]]] [:= :any]]]]
  "An open map schema with every key of `entity-key`'s `entity-keys` optional; not a `:select-keys` schema, which
  breaks the OpenAPI spec generation."
  [entity-key :- (into [:enum] (keys entity-keys))]
  (into [:map]
        (map (fn [key] [key {:optional true} :any]))
        (entity-keys entity-key)))

(mr/def ::table-entity
  [:merge ::base-entity
   [:map
    [:id   ::lib.schema.id/table]
    [:type [:= :table]]
    [:data (fields-for :table)]]])

(mr/def ::card-entity
  [:merge ::base-entity
   [:map
    [:id   ::lib.schema.id/card]
    [:type [:= :card]]
    [:data (fields-for :card)]]])

(mr/def ::snippet-entity
  [:merge ::base-entity
   [:map
    [:id   ::lib.schema.id/snippet]
    [:type [:= :snippet]]
    [:data (fields-for :snippet)]]])

(mr/def ::transform-entity
  [:merge ::base-entity
   [:map
    [:id   ::lib.schema.id/transform]
    [:type [:= :transform]]
    [:data (fields-for :transform)]]])

(mr/def ::dashboard-entity
  [:merge ::base-entity
   [:map
    [:id ::lib.schema.id/dashboard]
    [:type [:= :dashboard]]
    [:data (fields-for :dashboard)]]])

(mr/def ::document-entity
  [:merge ::base-entity
   [:map
    [:id   ::documents.schema/document.id]
    [:type [:= :document]]
    [:data (fields-for :document)]]])

(mr/def ::sandbox-entity
  [:merge ::base-entity
   [:map
    [:id   ::lib.schema.id/sandbox]
    [:type [:= :sandbox]]
    [:data (fields-for :sandbox)]]])

(mr/def ::segment-entity
  [:merge ::base-entity
   [:map
    [:id   ::lib.schema.id/segment]
    [:type [:= :segment]]
    [:data (fields-for :card)]]])

(mr/def ::measure-entity
  [:merge ::base-entity
   [:map
    [:id   ::lib.schema.id/measure]
    [:type [:= :measure]]
    [:data (fields-for :measure)]]])

(mr/def ::action-entity
  [:merge ::base-entity
   [:map
    [:id   ::lib.schema.id/action]
    [:type [:= :action]]
    [:data (fields-for :action)]]])

(mr/def ::data-app-entity
  [:merge ::base-entity
   [:map
    [:id   ms/PositiveInt]
    [:type [:= :data-app]]
    [:data (fields-for :data-app)]]])

(mu/defn- data-testing-entity :- vector?
  "The schema of a node of the saved tests or test fixtures of `entity-type`."
  [entity-type :- ::deps.dependency-types/dependency-types]
  [:merge ::base-entity
   [:map
    [:id   ms/PositiveInt]
    [:type [:= entity-type]]
    [:data (fields-for entity-type)]]])

(mr/def ::transform-test-entity "A transform test node." (data-testing-entity :transform-test))
(mr/def ::card-test-entity      "A card test node."      (data-testing-entity :card-test))
(mr/def ::segment-test-entity   "A segment test node."   (data-testing-entity :segment-test))
(mr/def ::measure-test-entity   "A measure test node."   (data-testing-entity :measure-test))
(mr/def ::action-test-entity    "An action test node."   (data-testing-entity :action-test))
(mr/def ::test-fixture-entity   "A test fixture node."   (data-testing-entity :test-fixture))

(mr/def ::entity
  [:multi {:dispatch :type}
   [:table          [:ref ::table-entity]]
   [:card           [:ref ::card-entity]]
   [:snippet        [:ref ::snippet-entity]]
   [:transform      [:ref ::transform-entity]]
   [:dashboard      [:ref ::dashboard-entity]]
   [:document       [:ref ::document-entity]]
   [:sandbox        [:ref ::sandbox-entity]]
   [:segment        [:ref ::segment-entity]]
   [:measure        [:ref ::measure-entity]]
   [:action         [:ref ::action-entity]]
   [:data-app       [:ref ::data-app-entity]]
   [:transform-test [:ref ::transform-test-entity]]
   [:card-test      [:ref ::card-test-entity]]
   [:segment-test   [:ref ::segment-test-entity]]
   [:measure-test   [:ref ::measure-test-entity]]
   [:action-test    [:ref ::action-test-entity]]
   [:test-fixture   [:ref ::test-fixture-entity]]])

(mr/def ::entity-data
  "The `:data` of an `::entity` as the helpers that filter and sort entities read it: the keys of `entity-keys`, each
  optional."
  (into [:map {:closed true}]
        (map (fn [k]
               [k {:optional true} (case k
                                     (:name :display_name) [:maybe :string]
                                     :view_count           [:maybe :int]
                                     ::data-value)]))
        (distinct (mapcat val entity-keys))))

(mr/def ::entity-node
  "An `::entity`, or a `::broken-dependent-entity`, as the helpers that filter and sort entities read it."
  [:map {:closed true}
   [:id                ::deps.dependency-types/entity-id]
   [:type              ::deps.dependency-types/dependency-types]
   [:data              ::entity-data]
   [:dependents_count  {:optional true} [:maybe [:ref ::usages]]]
   [:dependents_errors {:optional true} [:set [:ref ::dependent-error]]]])

(def ^:private Entity
  "Any dependency-tracked entity `entity-value` accepts, hydrated the way `hydrate-entities` hydrates it."
  [:or
   ::queries.schema/card
   :metabase.dashboards.schema/dashboard
   ::documents.schema/document
   :metabase.warehouse-schema.schema/table
   ::transforms.schema/transform
   :metabase.native-query-snippets.schema/native-query-snippet
   :metabase-enterprise.sandbox.schema/sandbox
   :metabase.segments.schema/segment
   :metabase.measures.schema/measure
   ::actions.schema/action
   :metabase.data-apps.schema/data-app
   ::data-testing.schema/saved-test.graph-node
   ::data-testing.schema/test-fixture.graph-node])

(mu/defn- entity-value :- ::entity
  [entity-type :- ::deps.dependency-types/dependency-types
   {:keys [id] :as entity} :- Entity
   usages :- [:maybe ::node->usages]
   errors :- [:maybe ::node->errors]]
  (cond-> {:id id
           :type entity-type
           :data (-> (select-keys entity (entity-keys entity-type))
                     (update-vals format-subentity))
           :dependents_count (usages [entity-type id])}
    errors (assoc :dependents_errors (get errors [entity-type id]))))

;; IMPORTANT: This map defines which fields to select when fetching entities for the dependency graph.
;; These field lists MUST be kept in sync with the frontend type definitions in:
;; frontend/src/metabase-types/api/dependencies.ts
;; (See CardDependencyNodeData, DashboardDependencyNodeData, etc.)
;;
;; Note: Some fields (like :creator, :collection) are added via t2/hydrate,
;; and others (like :last-edit-info) are computed/added separately.
;; This map only lists the base database columns to SELECT.
(def ^:private entity-select-fields
  {:card           [:id :name :description :type :display :database_id :query_type :collection_id :dashboard_id
                    :document_id :result_metadata
                    :created_at :creator_id :view_count]
   :dashboard      [:id :name :description :created_at :creator_id :collection_id :view_count]
   :document       [:id :name :created_at :creator_id :collection_id :view_count]
   :table          [:id :name :description :display_name :db_id :schema
                    :owner_user_id :owner_email]
   :transform      [:id :name :description :creator_id
                    ;; :source has to be selected otherwise the BE won't know what DB it belongs to
                    :source
                    :owner_user_id :owner_email]
   :snippet        [:id :name :description :created_at :creator_id :collection_id]
   :sandbox        [:id :table_id]
   :segment        [:id :name :description :created_at :creator_id :table_id]
   :measure        [:id :name :description :created_at :creator_id :table_id]
   :action         [:id :name :description :type :model_id :parameters :created_at :creator_id :collection_id]
   :data-app       [:id :slug :name :description :created_at]
   :transform-test [:id :name :description :created_at :creator_id :transform_id]
   :card-test      [:id :name :description :created_at :creator_id :card_id]
   :segment-test   [:id :name :description :created_at :creator_id :segment_id]
   :measure-test   [:id :name :description :created_at :creator_id :measure_id]
   :action-test    [:id :name :description :created_at :creator_id :action_id]
   :test-fixture   [:id :name :created_at :creator_id]})

(mr/def ::include-archived-items
  [:enum :exclude :all :only])

(mr/def ::visible-opts
  "The `:visible` filter-spec opts consumed by `metabase-enterprise.dependencies.db`."
  [:map {:closed true}
   [:user-id                ::lib.schema.id/user]
   [:is-superuser?          {:optional true} [:maybe :boolean]]
   [:is-data-analyst?       {:optional true} [:maybe :boolean]]
   [:include-archived-items {:optional true} ::include-archived-items]])

(mu/defn- current-user-visibility :- ::visible-opts
  "The current user, as the `:visible` filter-spec opts consumed by `metabase-enterprise.dependencies.db`.

  Analyst-wide visibility comes with the role rather than a permissions graph, so it pauses while the
  `advanced-permissions` feature is unavailable (see [[api/entitled-data-analyst?]])."
  [{:keys [include-archived-items]} :- [:maybe [:map {:closed true}
                                                [:include-archived-items {:optional true}
                                                 [:maybe ::include-archived-items]]]]]
  (cond-> {:user-id          api/*current-user-id*
           :is-superuser?    api/*is-superuser?*
           :is-data-analyst? (api/entitled-data-analyst?)}
    include-archived-items (assoc :include-archived-items include-archived-items)))

(mu/defn- readable-graph-dependencies :- ::graph/graph
  "The upstream dependency graph, restricted to the entities the current user can see."
  ([]
   (readable-graph-dependencies nil))
  ([opts :- [:maybe [:map {:closed true}
                     [:include-archived-items {:optional true} [:maybe ::include-archived-items]]]]]
   (dependency/filtered-graph-dependencies {:visible (current-user-visibility opts)})))

(mu/defn- readable-graph-dependents :- ::graph/graph
  "The downstream dependents graph, restricted to the entities the current user can see, to broken ones when `broken`,
  and, when `types` is given, to dependents whose type is one of `types`."
  ([]
   (readable-graph-dependents nil))
  ([{:keys [include-archived-items broken types] :or {include-archived-items :exclude}}
    :- [:maybe [:map {:closed true}
                [:include-archived-items {:optional true} [:maybe ::include-archived-items]]
                [:broken                 {:optional true} [:maybe :boolean]]
                [:types                  {:optional true} [:set ::deps.dependency-types/dependency-types]]]]]
   (dependency/filtered-graph-dependents
    (cond-> {:visible (current-user-visibility {:include-archived-items include-archived-items})}
      broken (assoc :broken? true)
      types  (assoc :types types)))))

(mu/defn- usage-groups :- [:map-of ::deps.schema/node :keyword]
  "The group under which each of the entities `nodes` counts among the dependents of what it depends on: a card's
  type, the group the `:usage-groups` of its spec gives, or else its entity type. An entity whose type has groups,
  but which has no group itself, as when it was deleted, is left out. One query per entity type that needs one."
  [nodes :- [:sequential ::deps.schema/node]]
  (into {}
        (mapcat (fn [[entity-type type-nodes]]
                  (let [ids               (mapv second type-nodes)
                        spec-usage-groups (:usage-groups (dependencies/entity-spec entity-type))
                        groups            (cond
                                            (= :card entity-type) (dependencies.db/card-types-by-id ids)
                                            spec-usage-groups     (spec-usage-groups ids))]
                    (for [[_ id :as node] type-nodes
                          :let            [group (get groups id (when-not (or spec-usage-groups (= :card entity-type))
                                                                  entity-type))]
                          :when           group]
                      [node group]))))
        (group-by first nodes)))

(mu/defn- node-usages :- ::node->usages
  "The number of direct dependents in `graph` of each of `nodes`, by the group that [[usage-groups]] gives each
  dependent."
  [graph :- ::graph/graph
   nodes :- [:sequential ::deps.schema/node]]
  (let [children-map (into {}
                           (keep (fn [[node children]]
                                   (when (seq children)
                                     [node children])))
                           (graph/children-of graph nodes))
        node->group  (usage-groups (into [] (comp cat (distinct)) (vals children-map)))]
    (update-vals children-map
                 (fn [children]
                   (reduce (fn [counts node]
                             (if-let [group (node->group node)]
                               (update counts group (fnil inc 0))
                               counts))
                           {}
                           children)))))

(mu/defn- shown-finding-error :- ::analysis-finding-error/analysis-finding-error
  "`finding-error` as the current user sees it: a test refusal's detail can name test fixtures and tables the user may
  not read, so a user who is neither admin nor data analyst sees a fixed detail in its place."
  [finding-error :- ::analysis-finding-error/analysis-finding-error]
  (cond-> finding-error
    (and (contains? dependencies.db/redacted-error-types (keyword (:error_type finding-error)))
         (not (or api/*is-superuser?* (api/entitled-data-analyst?))))
    (assoc :error_detail (tru "This test can no longer run as written. An admin or a data analyst can see why."))))

(mu/defn- node-downstream-errors :- [:maybe ::node->errors]
  "Fetches errors caused by the given source entities (what downstream entities they're breaking), in the raw
   AnalysisFindingError shape so that callers can tell which downstream entity each error belongs to. Filters out
   errors where the analyzed entity is not visible to the current user."
  [nodes-by-type :- ::nodes-by-type]
  (letfn [(errors-by-source-type-and-id [[source-type ids]]
            (when (seq ids)
              (let [finding-errors (dependencies.db/finding-errors-from-sources
                                    source-type ids (current-user-visibility nil))]
                (u/group-by (juxt :source_entity_type :source_entity_id)
                            shown-finding-error conj #{} finding-errors))))]
    (->> nodes-by-type
         (into {} (mapcat errors-by-source-type-and-id))
         not-empty)))

(defn- hydrate-root-collections
  "`entities` with the root collection of `collection-namespace`, hydrated once, as the `:collection` of those at the
  root."
  [entities collection-namespace]
  (let [root (collection.root/hydrated-root-collection collection-namespace)]
    (map #(collection.root/hydrate-root-collection % root) entities)))

(defn- subject-summary
  "What a saved-test node of `entity-type` shows of its subject `subject`: its id and name; a card's `type`; an
  action's `model_id`; the id, name, personal flag, type and namespace of its collection, when hydrated; and the id,
  database id and schema of its table, when hydrated. Nil for a missing subject."
  [subject entity-type]
  ;; Nested hydration leaves a missing subject as `{:collection nil}`, not nil.
  (when (:id subject)
    (cond-> (select-keys subject (case entity-type
                                   :card-test   [:id :name :type]
                                   :action-test [:id :name :model_id]
                                   [:id :name]))
      (:collection subject) (assoc :collection (select-keys (:collection subject)
                                                            [:id :name :is_personal :type :namespace]))
      (:table subject)      (assoc :table (select-keys (:table subject) [:id :db_id :schema])))))

(defn- subject-hydration-key
  [entity-type]
  (:subject-hydration-key (dependencies/entity-spec entity-type)))

(defn- hydrate-with-subjects
  "`entities` of `entity-type`, each with its subject under `subject-key`, as [[subject-summary]] gives it. A subject of
  a type whose node shows its collection comes with that collection; the segment of a segment test, and the measure
  of a measure test, comes with its table."
  [entity-type subject-key entities]
  (let [subject-type (dependencies/model-type (t2/model-for-automagic-hydration (dependencies/entity-model entity-type)
                                                                                subject-key))]
    (map #(update % subject-key subject-summary entity-type)
         (t2/hydrate entities :creator :last_run (cond
                                                   (some #{:collection} (entity-keys subject-type))
                                                   [subject-key [:collection :is_personal]]

                                                   (#{:segment-test :measure-test} entity-type)
                                                   [subject-key :table]

                                                   :else
                                                   subject-key)))))

(defn- hydrate-entities-without-subjects
  "`entities` of `entity-type`, a type whose entities have no subject, hydrated with what the dependency graph
  responses show."
  [entity-type entities]
  (case entity-type
    :card (-> entities
              (t2/hydrate :creator :dashboard :document [:collection :is_personal])
              (hydrate-root-collections nil)
              (revisions/with-last-edit-info :card))
    :table (t2/hydrate entities :fields [:db :json_access] :transform :owner)
    :transform (-> entities
                   (t2/hydrate :creator :table-with-db-and-fields :last_run :collection :owner)
                   (hydrate-root-collections :transforms))
    :dashboard (-> entities
                   (t2/hydrate :creator [:collection :is_personal])
                   (hydrate-root-collections nil)
                   (revisions/with-last-edit-info :dashboard))
    :document (-> entities
                  (t2/hydrate :creator [:collection :is_personal])
                  (hydrate-root-collections nil))
    :sandbox (t2/hydrate entities [:table [:db :json_access] :fields])
    :snippet (-> entities
                 (t2/hydrate :creator :collection)
                 (hydrate-root-collections :snippets))
    (:segment :measure) (t2/hydrate entities :creator [:table [:db :json_access]])
    :action (->> (t2/hydrate entities :creator [:collection :is_personal])
                 (map #(collection.root/hydrate-root-collection
                        %
                        (collection.root/root-collection-with-ui-details
                         (dependencies.db/action-root-namespace (nil? (:model_id %)))))))
    ;; Like the data-app API, which gives a non-admin only an app's names.
    :data-app (cond->> entities
                (not api/*is-superuser?*) (map #(select-keys % [:id :slug :name])))
    :test-fixture (t2/hydrate entities :creator)))

(mu/defn- hydrate-entities :- [:sequential Entity]
  "`entities` of the entity type `entity-type`, hydrated with what the dependency graph responses show."
  [entity-type :- ::deps.dependency-types/dependency-types
   entities    :- [:sequential Entity]]
  (if-let [subject-key (subject-hydration-key entity-type)]
    (hydrate-with-subjects entity-type subject-key entities)
    (hydrate-entities-without-subjects entity-type entities)))

(mu/defn- fetch-and-hydrate-nodes :- [:map-of ::deps.schema/node Entity]
  "Fetches and hydrates entities for the given nodes.
   Returns a map from [entity-type entity-id] -> hydrated entity."
  [nodes-by-type :- ::nodes-by-type]
  (into {}
        (mapcat (fn [[entity-type entity-ids]]
                  (when (seq entity-ids)
                    (let [fields (entity-select-fields entity-type)]
                      (->> (dependencies.db/entities-with-columns entity-type fields entity-ids)
                           (hydrate-entities entity-type)
                           (map (fn [entity]
                                  [[entity-type (:id entity)] entity])))))))
        nodes-by-type))

(mu/defn- expanded-nodes :- [:sequential ::entity]
  "The `::entity` of each of `nodes` the current user can see, with its dependent counts from `downstream-graph`."
  [downstream-graph :- ::graph/graph
   nodes            :- [:sequential ::deps.schema/node]]
  (let [usages (node-usages downstream-graph nodes)
        nodes-by-type (-> (group-by first nodes)
                          (update-vals #(map second %)))
        hydrated-entities (fetch-and-hydrate-nodes nodes-by-type)
        nodes-by-type-and-id
        (into {}
              (map (fn [[node-key entity]]
                     [node-key (entity-value (first node-key) entity usages nil)]))
              hydrated-entities)]
    (keep nodes-by-type-and-id nodes)))

(mr/def ::graph-response
  [:map
   [:nodes [:sequential ::entity]]
   [:edges [:sequential [:map
                         [:from_entity_type ::deps.dependency-types/dependency-types]
                         [:from_entity_id ::deps.dependency-types/entity-id]
                         [:to_entity_type ::deps.dependency-types/dependency-types]
                         [:to_entity_id ::deps.dependency-types/entity-id]]]]])

(mu/defn- readable-upstream-nodes! :- [:sequential ::deps.schema/node]
  "The entity of `entity-type` with `id`, and every entity that the current user can see and that it reaches through
  entities the user can see, directly or transitively, archived ones included. Throws unless the current user can read
  the entity. After that check, on a server whose scheduler is disabled, computes the dependencies that await
  computation, which writes to the app DB."
  [entity-type :- [:maybe ::deps.dependency-types/dependency-types]
   id          :- [:maybe ::deps.dependency-types/entity-id]]
  (api/read-check (dependencies.db/entity entity-type id))
  (task.dependency/drain-unless-scheduled!)
  (let [starting-nodes [[entity-type id]]]
    (vec (into (set starting-nodes)
               (graph/transitive (readable-graph-dependencies {:include-archived-items :all}) starting-nodes)))))

(api.macros/defendpoint :get "/graph" :- ::graph-response
  "This endpoint takes an :id and a supported entity :type, and returns a graph of all its upstream dependencies.
  The graph is represented by a list of :nodes and a list of :edges. Each node has an :id, :type, :data (which
  depends on the node type), and a map :dependents_count of the number of its direct dependents per entity type, with
  cards, and card tests, split by card type. Each edge is a :model/Dependency. On a node whose scheduler is disabled,
  the dependencies awaiting computation are computed first."
  [_route-params
   {:keys [id type]} :- [:map {:closed true}
                         [:id {:optional true} ms/PositiveInt]
                         [:type {:optional true} ::deps.dependency-types/dependency-types]]]
  (let [nodes            (readable-upstream-nodes! type id)
        downstream-graph (graph/cached-graph (readable-graph-dependents))
        edge-graph       (graph/cached-graph (readable-graph-dependents {:include-archived-items :all}))]
    {:nodes (expanded-nodes downstream-graph nodes)
     :edges (graph/edges-between edge-graph nodes)}))

(def ^:private sort-directions
  "Valid sort directions for dependency item endpoints."
  #{:asc :desc})

(def ^:private dependents-sort-columns
  "Valid sort columns for the /graph/dependents endpoint."
  #{:name :location :view-count})

(mu/defn- entity-name :- [:maybe :string]
  "Returns the name string for an entity based on its type. Might return nil."
  [entity :- ::entity-node]
  (let [data (:data entity)]
    (case (:type entity)
      :table             (:display_name data)
      :sandbox           nil
      (:name data))))

(mu/defn- entity-location :- [:maybe :string]
  "Returns the location string for an entity based on its type. Might return nil."
  [entity :- ::entity-node]
  (let [data (:data entity)]
    (if-let [subject-key (subject-hydration-key (:type entity))]
      (-> data subject-key :name)
      (case (:type entity)
        :card                                              (or (-> data :dashboard :name)
                                                               (-> data :document :name)
                                                               (-> data :collection :name))
        :table                                             (-> data :db :name)
        (:transform :snippet :dashboard :document :action) (-> data :collection :name)
        :sandbox                                           nil
        (:segment :measure)                                (-> data :table :display_name)
        nil))))

(mu/defn- string-matches-query? :- [:maybe :boolean]
  "Returns true if `s` is a string and its lower-case version contains the string `query`.
  `query` is expected to be lower-case."
  [s     :- [:maybe :string]
   query :- :string]
  (some-> s u/lower-case-en (str/includes? query)))

(mu/defn- entity-matches-query? :- [:maybe :boolean]
  "Returns true if `entity`'s name or location contains the string `query` (case-insensitive)."
  [entity :- ::entity-node
   query  :- :string]
  (let [q (u/lower-case-en query)]
    (or (string-matches-query? (entity-name entity) q)
        (string-matches-query? (entity-location entity) q))))

(mu/defn- in-personal-collection? :- [:maybe :boolean]
  "Returns true if `entity` is in a personal collection, or is a saved test whose subject is."
  [entity :- ::entity-node]
  (let [subject-key (subject-hydration-key (:type entity))]
    (get-in entity (if subject-key
                     [:data subject-key :collection :is_personal]
                     [:data :collection :is_personal]))))

(mu/defn- sort-dependents :- [:sequential ::entity-node]
  "Sort `entities` by `sort-column` in `sort-direction`."
  [entities       :- [:sequential ::entity-node]
   sort-column    :- (into [:enum] dependents-sort-columns)
   sort-direction :- (into [:enum] sort-directions)]
  (let [key-fn  (case sort-column
                  :name       #(some-> (entity-name %) u/lower-case-en)
                  :location   #(some-> (entity-location %) u/lower-case-en)
                  :view-count #(or (-> % :data :view_count) 0))
        comp-fn (cond->> compare
                  (= sort-direction :desc) (comp -))]
    (sort-by key-fn comp-fn entities)))

(def ^:private types-arg
  [:or
   ::deps.dependency-types/dependency-types
   [:sequential ::deps.dependency-types/dependency-types]])

(def ^:private card-types-arg
  [:or
   (ms/enum-decode-keyword lib.schema.metadata/card-types)
   [:sequential (ms/enum-decode-keyword lib.schema.metadata/card-types)]])

(def ^:private dependents-args
  [:map {:closed true}
   [:id                            ms/PositiveInt]
   [:type                          ::deps.dependency-types/dependency-types]
   [:dependent-types               {:optional true} types-arg]
   [:dependent-card-types          {:optional true} card-types-arg]
   [:dependent-card-test-types     {:optional true} card-types-arg]
   [:broken                        {:optional true} :boolean]
   [:query                         {:optional true} :string]
   [:include-personal-collections  {:optional true} :boolean]
   [:sort-column                   {:optional true} (ms/enum-decode-keyword dependents-sort-columns)]
   [:sort-direction                {:optional true} (ms/enum-decode-keyword sort-directions)]])

(mr/def ::node-row
  "What coverage reads of a node's row: its id, its name, its type for a card or an action, a data app's slug and a
  table's display name."
  [:map {:closed true}
   [:id           ::deps.dependency-types/entity-id]
   [:name         {:optional true} [:maybe :string]]
   [:type         {:optional true} :keyword]
   [:slug         {:optional true} [:maybe :string]]
   [:display_name {:optional true} [:maybe :string]]])

(mu/defn- node-rows :- [:map-of ::deps.schema/node ::node-row]
  "The row of each of `nodes` that exists, by node, with the columns of `::node-row` that the graph responses select
  for its type."
  [nodes :- [:sequential ::deps.schema/node]]
  (into {}
        (mapcat (fn [[entity-type type-nodes]]
                  (map (fn [row] [[entity-type (:id row)] row])
                       (dependencies.db/entities-with-columns entity-type
                                                              (filterv (set (entity-select-fields entity-type))
                                                                       [:id :name :type :slug :display_name])
                                                              (mapv second type-nodes)))))
        (group-by first nodes)))

(mr/def ::coverage-scope
  "The entity a coverage report starts from: its type, its id, its name (for a table, its display name; nil for a
  sandbox or for a table without a display name), and a data app's slug."
  [:map {:closed true}
   [:type ::deps.dependency-types/dependency-types]
   [:id   ::deps.dependency-types/entity-id]
   [:name [:maybe :string]]
   [:slug {:optional true} :string]])

(mr/def ::coverage-response
  "The coverage of an entity and of what it depends on, and the entity it starts from as `scope`."
  [:merge
   ::data-testing.schema/coverage
   [:map {:closed true}
    [:scope ::coverage-scope]]])

(api.macros/defendpoint :get "/graph/coverage" :- ::coverage-response
  "The test coverage of the entity with `type` and `id` and of every entity among its `GET /graph` nodes. Lists each
  card, transform, segment, measure and query action among those nodes that the current user can read, with its status
  and the saved tests of it that the user can read; each test has the status, id and start time of its newest run. A
  Python transform is listed, though no test of it can be saved. Also returns counts by status and by kind, and
  `scope`: the type, id and name of the starting entity, and a data app's slug. Needs Data Studio access and the
  transforms testing feature."
  [_route-params
   {root-id :id, root-type :type} :- [:map {:closed true}
                                      [:id   ::deps.dependency-types/entity-id]
                                      [:type ::deps.dependency-types/dependency-types]]
   _body
   _request]
  (premium-features/assert-has-feature :transforms-testing (tru "Transforms Testing"))
  (api/check-data-studio-access)
  ;; The nodes of `GET /graph`, from its permission walk. The walk can show a node that the user cannot read, such as
  ;; a transform that reads a table a data analyst may not query. `readable-subject-tests` leaves out such a node and
  ;; its tests: listed without its tests, it would show as `uncovered`.
  (let [nodes    (readable-upstream-nodes! root-type root-id)
        rows     (node-rows nodes)
        root     (rows [root-type root-id])
        {:keys [subjects tests]} (data-testing/readable-subject-tests
                                  (into []
                                        (keep (fn [[entity-type :as node]]
                                                (when-let [row (rows node)]
                                                  (data-testing/coverage-subject entity-type
                                                                                 (select-keys row [:id :name :type])))))
                                        nodes))]
    (assoc (data-testing/coverage subjects tests)
           :scope (cond-> {:type root-type
                           :id   root-id
                           :name (entity-name {:id   root-id
                                               :type root-type
                                               :data (select-keys root [:name :display_name])})}
                    (= :data-app root-type) (assoc :slug (:slug root))))))

(api.macros/defendpoint :get "/graph/dependents" :- [:sequential ::entity]
  "Returns a list of dependents for the specified entity.

   Required parameters:
   - `id`: The ID of the entity
   - `type`: The type of the entity (card, table, dashboard, etc.)

   Optional parameters:
   - `dependent-types`: Dependency types to filter by. Can be single value or array.
     If not provided, returns every type.
     Example: ?dependent-types=card&dependent-types=dashboard
   - `dependent-card-types`: Card types to filter by when dependent-types includes :card.
     Ignored if dependent-types doesn't include :card. Example: ?dependent-card-types=question&dependent-card-types=model
   - `dependent-card-test-types`: The types of the cards of the card tests to filter by when dependent-types includes
     :card-test.
   - `broken`: Return only broken entities (default: false)
   - `query`: Search string to filter results by name or location (case-insensitive)
   - `include-personal-collections`: Include items in personal collections (default: false)
   - `sort-column`: Column to sort by - name, location, or view-count (default: name)
   - `sort-direction`: Sort direction - asc or desc (default: asc)

   On a node whose scheduler is disabled, the dependencies awaiting computation are computed first."
  [_route-params
   {:keys [id type dependent-types dependent-card-types dependent-card-test-types broken
           query include-personal-collections sort-column sort-direction]
    :or {include-personal-collections false
         sort-column :name
         sort-direction :asc}} :- dependents-args]
  (api/read-check (dependencies.db/entity type id))
  (task.dependency/drain-unless-scheduled!)
  (let [dep-types-set (cond
                        (nil? dependent-types) deps.dependency-types/dependency-types
                        (sequential? dependent-types) (set dependent-types)
                        :else #{dependent-types})
        downstream-graph (graph/cached-graph (readable-graph-dependents {:broken broken}))
        nodes (vec (-> (graph/children-of (readable-graph-dependents {:broken broken :types dep-types-set}) [[type id]])
                       (get [type id])))
        type-set (fn [types]
                   (if (some? types) (set (u/one-or-many types)) lib.schema.metadata/card-types))
        card-types-set      (type-set dependent-card-types)
        card-test-types-set (type-set dependent-card-test-types)
        dependents-filter
        (comp
         ;; Filter by dependent types and card types
         (filter (fn [node]
                   (and (or (nil? dep-types-set)
                            (contains? dep-types-set (:type node)))
                        (case (:type node)
                          :card      (contains? card-types-set (-> node :data :type))
                          :card-test (contains? card-test-types-set (-> node :data :card :type))
                          true))))
         ;; Filter out personal collections unless explicitly included
         (if include-personal-collections
           identity
           (remove in-personal-collection?))
         ;; Filter by query (sandboxes are excluded since they have no name or location)
         (if query
           (filter #(entity-matches-query? % query))
           identity))]
    (-> (into [] dependents-filter (expanded-nodes downstream-graph nodes))
        (sort-dependents sort-column sort-direction))))

(def ^:private breaking-items-sort-columns
  "Valid sort columns for /graph/broken and /graph/unreferenced endpoints."
  #{:name :location :dependents-with-errors :dependents-errors})

(def ^:private dependency-items-args
  [:map {:closed true}
   [:types {:optional true} types-arg]
   [:card-types {:optional true} card-types-arg]
   [:query {:optional true} :string]
   [:include-personal-collections {:optional true} :boolean]
   [:sort-column {:optional true} (ms/enum-decode-keyword breaking-items-sort-columns)]
   [:sort-direction {:optional true} (ms/enum-decode-keyword sort-directions)]])

(mu/defn- dependency-item-params :- ::dependencies.db/dependency-item-filter-params
  [query-type :- [:enum :unreferenced :breaking]
   {:keys [types card-types query include-personal-collections sort-column]
    :or {card-types (vec lib.schema.metadata/card-types)
         include-personal-collections false
         sort-column :name}} :- [:maybe dependency-items-args]]
  (let [types (or types (case query-type
                          :unreferenced (into []
                                              (remove (comp :dependent-only? dependencies/entity-spec))
                                              deps.dependency-types/dependency-types)
                          :breaking (vec (mc/children (mr/resolve-schema ::lib.schema.validate/source-entity-type)))))
        selected-types (if (sequential? types) types [types])]
    (merge (current-user-visibility nil)
           {:query-type query-type
            :entity-types selected-types
            :card-types (if (sequential? card-types) card-types [card-types])
            :search-text query
            :include-personal-collections? include-personal-collections
            :sort-column sort-column})))

(mu/defn- dependency-item-page-ids
  "A page of [[dependencies.db/dependency-item-ids]] for `item-params`, sorted in the request's `sort-direction`
  (default `:asc`)."
  [item-params :- ::dependencies.db/dependency-item-filter-params
   {:keys [sort-direction] :or {sort-direction :asc}} :- [:maybe dependency-items-args]
   offset :- ms/IntGreaterThanOrEqualToZero
   limit :- ms/PositiveInt]
  (dependencies.db/dependency-item-ids
   (assoc item-params :sort-direction sort-direction :offset offset :limit limit)))

(def ^:private counted-list-args
  "The list args `/counts` accepts for each list, prefixed with the list's query type."
  {:types                        types-arg
   :card-types                   card-types-arg
   :include-personal-collections :boolean})

(mu/defn- counts-arg-key :- :keyword
  "The `/counts` param naming `query-type`'s list `arg`, e.g. `:breaking-types`."
  [query-type :- [:enum :breaking :unreferenced]
   arg        :- :keyword]
  (keyword (str (name query-type) "-" (name arg))))

(def ^:private counts-args
  (into [:map {:closed true}]
        (for [query-type [:breaking :unreferenced]
              [arg schema] counted-list-args]
          [(counts-arg-key query-type arg) {:optional true} schema])))

(mu/defn- counted-list-params :- dependency-items-args
  "The `query-type` list's args among the prefixed `/counts` `params`."
  [query-type :- [:enum :breaking :unreferenced]
   params     :- [:maybe counts-args]]
  (into {}
        (keep (fn [arg]
                (let [value (get params (counts-arg-key query-type arg))]
                  (when (some? value)
                    [arg value]))))
        (keys counted-list-args)))

(api.macros/defendpoint :get "/counts" :- [:map {:closed true}
                                           [:breaking nat-int?]
                                           [:unreferenced nat-int?]]
  "Returns the `total` of the `/graph/breaking` and `/graph/unreferenced` lists in one request.

   Accepts each list's `types`, `card-types`, and `include-personal-collections` params, prefixed with the list's
   name (e.g. `breaking-types`, `unreferenced-include-personal-collections`). Omitted params use the list's
   defaults."
  [_route-params
   params :- counts-args
   _body _request]
  (into {}
        (map (fn [query-type]
               [query-type (dependencies.db/dependency-item-count
                            (dependency-item-params query-type (counted-list-params query-type params)))]))
        [:breaking :unreferenced]))

(def ^:private dependency-items-response
  [:map
   [:data [:sequential ::entity]]
   [:total nat-int?]
   [:offset nat-int?]
   [:limit ms/PositiveInt]])

(api.macros/defendpoint :get "/graph/unreferenced" :- dependency-items-response
  "Returns a list of all unreferenced items in the instance.
   An unreferenced item is one that no other item uses. An edge from a saved test is not a use, except an edge to a
   test fixture.

   Accepts optional parameters for filtering:
   - `types`: List of entity types to include (e.g., [:card :transform :snippet :dashboard]). If not provided, every
     type but saved tests.
   - `card-types`: List of card types to include when filtering cards (e.g., [:question :model :metric])
   - `query`: Search string to filter by name or location
   - `include-personal-collections`: Controls whether items in personal collections are included (default: false)
   - `sort-column`: Sort column - `:name`, `:location`, `:dependents-errors`, or `:dependents-with-errors` (default: `:name`)
   - `sort-direction`: Sort direction - `:asc` or `:desc` (default: `:asc`)
   - `offset`: Default 0
   - `limit`: Default 50

   Returns a map with:
   - `data`: List of unreferenced items, each with `:id`, `:type`, and `:data` fields
   - `total`: Total count of matched items
   - `offset`: Applied offset
   - `limit`: Applied limit"
  {:paging [:limit :offset]}
  [_route-params
   params :- dependency-items-args
   _body _request]
  (let [offset (or (request/offset) 0)
        limit (or (request/limit) 50)
        item-params (dependency-item-params :unreferenced params)
        all-ids (dependency-item-page-ids item-params params offset limit)
        downstream-graph (graph/cached-graph (readable-graph-dependents))
        total (dependencies.db/dependency-item-count item-params)]
    {:data   (expanded-nodes downstream-graph all-ids)
     :limit  limit
     :offset offset
     :total  total}))

(api.macros/defendpoint :get "/graph/breaking" :- dependency-items-response
  "Returns a list of entities that are breaking other entities (sources of errors).
   These are entities that others depend on, where those dependents have validation errors traced back to this
   source entity.

   Accepts optional parameters for filtering:
   - `types`: List of source entity types (default: every type an error can name as its source)
   - `card-types`: List of card types to include when filtering cards (e.g., `[:question :model :metric]`)
   - `query`: Search string to filter by name or location
   - `include-personal-collections`: Controls whether items in personal collections are included (default: false)
   - `sort-column`: Sort column - `:name`, `:location`, `:dependents-errors`, or `:dependents-with-errors` (default: `:name`)
   - `sort-direction`: Sort direction - `:asc` or `:desc` (default: `:asc`)
   - `offset`: Default 0
   - `limit`: Default 50

   Returns a map with:
   - `data`: List of breaking source entities
   - `total`: Total count of matched items
   - `offset`: Applied offset
   - `limit`: Applied limit"
  {:paging [:limit :offset]}
  [_route-params
   params :- dependency-items-args
   _body _request]
  (let [offset (or (request/offset) 0)
        limit (or (request/limit) 50)
        item-params (dependency-item-params :breaking params)
        all-ids (dependency-item-page-ids item-params params offset limit)
        downstream-graph (graph/cached-graph (readable-graph-dependents))
        nodes-by-type (u/group-by first second all-ids)
        downstream-errors (node-downstream-errors nodes-by-type)
        total (dependencies.db/dependency-item-count item-params)
        usages (node-usages downstream-graph all-ids)
        node->entity (fetch-and-hydrate-nodes nodes-by-type)
        data (into []
                   (keep (fn [[entity-type :as node]]
                           (when-let [entity (node->entity node)]
                             (entity-value entity-type entity usages downstream-errors))))
                   all-ids)]
    {:data   data
     :offset offset
     :limit  limit
     :total  total}))

(def ^:private broken-dependents-args
  [:map {:closed true}
   [:id                            ms/PositiveInt]
   [:type                          ::deps.dependency-types/dependency-types]
   [:dependent-types               {:optional true} types-arg]
   [:dependent-card-types          {:optional true} card-types-arg]
   [:dependent-card-test-types     {:optional true} card-types-arg]
   [:include-personal-collections  {:optional true} :boolean]
   [:sort-column                   {:optional true} (ms/enum-decode-keyword dependents-sort-columns)]
   [:sort-direction                {:optional true} (ms/enum-decode-keyword sort-directions)]])

(mr/def ::broken-dependent-entity
  "Entity returned by /graph/broken endpoint - includes errors but no dependents_count."
  [:map
   [:id   pos-int?]
   [:type :keyword]
   [:data [:map]]])

(api.macros/defendpoint :get "/graph/broken" :- [:sequential ::broken-dependent-entity]
  "Returns the broken dependents for a specific source entity.
   These are entities that have validation errors traced back to the specified source.

   Required parameters:
   - `id`: The ID of the source entity
   - `type`: The type of the source entity (card, table)

   Optional parameters:
   - `dependent-types`: Dependency types to filter by. Can be single value or array.
   - `dependent-card-types`: Card types to filter by when dependent-types includes :card.
   - `dependent-card-test-types`: The types of the cards of the card tests to filter by when dependent-types includes
     :card-test.
   - `include-personal-collections`: Include items in personal collections (default: false)
   - `sort-column`: Column to sort by - name, location, or view-count (default: name)
   - `sort-direction`: Sort direction - asc or desc (default: asc)"
  [_route-params
   {:keys [id dependent-types dependent-card-types dependent-card-test-types include-personal-collections sort-column
           sort-direction]
    entity-type :type
    :or {include-personal-collections false
         sort-column :name
         sort-direction :asc}} :- broken-dependents-args]
  (api/read-check (dependencies.db/entity entity-type id))
  (let [normalize-types (fn normalize-types [types]
                          (if (keyword? types)
                            [(name types)]
                            (not-empty (map name types))))
        dep-types (normalize-types dependent-types)
        card-types (normalize-types dependent-card-types)
        card-test-types (some-> dependent-card-test-types u/one-or-many not-empty set)
        broken-pairs (dependencies.db/broken-entity-pairs
                      (merge (current-user-visibility nil)
                             {:source-entity-type entity-type
                              :source-entity-id id
                              :dependent-types dep-types
                              :dependent-card-types card-types}))
        nodes (map (fn [{:keys [entity_type entity_id]}]
                     [(keyword entity_type) entity_id])
                   broken-pairs)
        nodes-by-type (-> (group-by first nodes)
                          (update-vals #(map second %)))]
    (-> (into [] (cond-> (map (fn [[[entity-type entity-id] entity]]
                                {:id entity-id
                                 :type entity-type
                                 :data (-> (select-keys entity (entity-keys entity-type))
                                           (update-vals format-subentity))}))
                   (not include-personal-collections) (comp (remove in-personal-collection?))
                   ;; a card test counts under the type of its card, which its hydrated summary holds
                   card-test-types (comp (filter #(or (not= :card-test (:type %))
                                                      (contains? card-test-types
                                                                 (keyword (-> % :data :card :type)))))))
              (fetch-and-hydrate-nodes nodes-by-type))
        (sort-dependents sort-column sort-direction))))

(api.macros/defendpoint :get "/backfill-status" :- [:map
                                                    [:complete :boolean]
                                                    [:failed [:sequential [:map
                                                                           [:type ::deps.dependency-types/dependency-types]
                                                                           [:id   ms/PositiveInt]]]]]
  "Whether no entity awaits the computation of its dependencies, as `complete`, and the entities whose dependencies
  the job gave up computing until they change, as `failed`, for superusers. Those don't count as awaiting, so the
  graph is only whole when `complete` is true and `failed` is empty."
  [_route-params _query-params]
  (api/check-superuser)
  ;; Unpaged, assuming the job gives up on few entities. Page `failed` if instances with many show up.
  {:complete (not (deps.dependency-status/has-pending-entities?))
   :failed   (mapv (fn [{:keys [entity_type entity_id]}] {:type entity_type :id entity_id})
                   (dependencies.db/given-up-dependency-statuses))})

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/dependencies` routes."
  (handlers/routes
   (api.macros/ns-handler *ns* +auth)))
