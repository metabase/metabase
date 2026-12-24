(ns metabase.xrays.transforms.core
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.xrays.db :as xrays.db]
   [metabase.xrays.domain-entities.core :as de]
   [metabase.xrays.domain-entities.specs :as domain-entities.specs :refer [*domain-entity-specs* DomainEntitySpec]]
   [metabase.xrays.transforms.specs :refer [*transform-specs* TransformSpec]]
   [toucan2.core :as t2]))

(def ^:private Tableset
  [:sequential
   [:and
    (ms/InstanceOf :model/Table)
    [:merge
     :metabase.warehouse-schema.schema/table
     [:map {:closed true}
      [:domain_entity [:maybe ::domain-entities.specs/instantiated-domain-entity]]]]]])

(mu/defn- find-tables-with-domain-entity :- Tableset
  [tableset           :- Tableset
   domain-entity-spec :- DomainEntitySpec]
  (filter #(-> % :domain_entity :type (isa? (:type domain-entity-spec))) tableset))

(mu/defn- tables-matching-requirements :- [:maybe Tableset]
  [tableset           :- Tableset
   {:keys [requires]} :- TransformSpec]
  (let [matches (map (comp (partial find-tables-with-domain-entity tableset)
                           @*domain-entity-specs*)
                     requires)]
    (when (every? (comp #{1} count) matches)
      (map first matches))))

(mu/defn- tableset :- Tableset
  [db-id  :- ::lib.schema.id/database
   schema :- [:maybe :string]]
  (-> (xrays.db/tables-in-schema db-id schema)
      de/with-domain-entity
      (t2/hydrate :fields)))

(defn candidates
  "Return a list of candidate transforms for a given table."
  [table]
  (filter (comp (partial some (comp #{(u/the-id table)} u/the-id))
                (partial tables-matching-requirements (tableset (:db_id table) (:schema table))))
          @*transform-specs*))
