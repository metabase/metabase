(ns ^{:instrument/args true} metabase.embedding-hub.db
  "Application database queries for the embedding hub module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module never talks to `toucan2.core` itself."
  (:require
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn user-added-database? :- :boolean
  "Whether a database other than the sample and audit ones exists."
  []
  (t2/exists? :model/Database {:where [:and
                                       [:= :is_sample false]
                                       [:= :is_audit false]]}))

(mu/defn sample-database-id :- [:maybe ms/PositiveInt]
  "The id of the sample database, or nil."
  []
  (t2/select-one-pk :model/Database :is_sample true))

(mu/defn uploaded-table? :- :boolean
  "Whether the database with `database-id` has an active uploaded table."
  [database-id :- ms/PositiveInt]
  (t2/exists? :model/Table {:where [:and
                                    [:= :active true]
                                    [:= :is_upload true]
                                    [:= :db_id database-id]]}))

(mu/defn user-created-dashboard? :- :boolean
  "Whether an unarchived dashboard exists outside `example-dashboard-id` and `audit-collection-ids`."
  [example-dashboard-id :- [:maybe ms/PositiveInt]
   audit-collection-ids :- [:sequential ms/PositiveInt]]
  (t2/exists? :model/Dashboard {:where (cond-> [:and
                                                [:= :archived false]]
                                         example-dashboard-id (conj [:not= :id example-dashboard-id])
                                         (seq audit-collection-ids) (conj [:or
                                                                           [:is :collection_id nil]
                                                                           [:not-in :collection_id audit-collection-ids]]))}))

(mu/defn user-created-model? :- :boolean
  "Whether an unarchived model exists outside the audit collection with `audit-collection-id` and the sample
  collections."
  [audit-collection-id :- [:maybe ms/PositiveInt]]
  (t2/exists? :model/Card {:where [:and
                                   [:= :type "model"]
                                   [:= :archived false]
                                   [:or
                                    [:and
                                     [:!= :collection_id audit-collection-id]
                                     [:not [:exists ^:allow-subquery
                                            {:select [1]
                                             :from   [[(t2/table-name :model/Collection) :sample_coll]]
                                             :where  [:and
                                                      [:= :sample_coll.is_sample true]
                                                      [:= :sample_coll.id (u/qualified-key (t2/table-name :model/Card) :collection_id)]]}]]]
                                    [:is :collection_id nil]]]}))

(mu/defn sandbox? :- :boolean
  "Whether a Sandbox exists."
  []
  (t2/exists? :model/Sandbox))

(mu/defn active-tenant? :- :boolean
  "Whether an active Tenant exists."
  []
  (t2/exists? :model/Tenant :is_active true))

(mu/defn shared-tenant-collection? :- :boolean
  "Whether an unarchived shared tenant collection exists."
  []
  (t2/exists? :model/Collection {:where [:and
                                         [:= :namespace "shared-tenant-collection"]
                                         [:= :archived false]]}))

(mu/defn shared-tenant-collection-id :- [:maybe ms/PositiveInt]
  "The id of an unarchived shared tenant collection, or nil."
  []
  (t2/select-one-pk :model/Collection {:where [:and
                                               [:= :namespace "shared-tenant-collection"]
                                               [:= :archived false]]}))

(mu/defn dashboard-in-collection? :- :boolean
  "Whether an unarchived dashboard lives in the collection with `collection-id`."
  [collection-id :- ms/PositiveInt]
  (t2/exists? :model/Dashboard {:where [:and
                                        [:= :collection_id collection-id]
                                        [:= :archived false]]}))

(mu/defn connection-impersonation? :- :boolean
  "Whether a ConnectionImpersonation exists."
  []
  (t2/exists? :model/ConnectionImpersonation))

(mu/defn database-router? :- :boolean
  "Whether a DatabaseRouter exists."
  []
  (t2/exists? :model/DatabaseRouter))

(mu/defn embedding-enabled-card? :- :boolean
  "Whether a Card is published as a guest embed."
  []
  (t2/exists? :model/Card :enable_embedding true))

(mu/defn embedding-enabled-dashboard? :- :boolean
  "Whether a Dashboard is published as a guest embed."
  []
  (t2/exists? :model/Dashboard :enable_embedding true))

(mu/defn custom-embedding-theme? :- :boolean
  "Whether an EmbeddingTheme that Metabase did not seed exists."
  []
  (t2/exists? :model/EmbeddingTheme :is_default false))
