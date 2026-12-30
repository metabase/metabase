(ns ^{:instrument/args true} metabase.metrics.db
  "Application database queries for the metrics module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for hydration."
  (:require
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.collections.core :as collections]
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(defn- visible-metric-cards-where
  "The `:where` clause selecting the unarchived metric Cards the current user can read. Mirrors
  `metabase.queries.core/visible-metric-cards-where-clause`, which this namespace cannot call: the queries module
  requires the metrics module, so requiring it back here would close a load cycle."
  []
  [:and
   [:= :type "metric"]
   [:= :archived false]
   (collections/not-sandbox-question-clause (u/qualified-key (t2/table-name :model/Card) :collection_id))
   (perms/visible-collections-filter-clause (u/qualified-key (t2/table-name :model/Card) :collection_id) (api/current-user-info) {:include-trash-collection? false
                                                                                                                                  :include-archived-items    :exclude
                                                                                                                                  :permission-level          :read
                                                                                                                                  :root-namespace            nil})])

(mu/defn visible-metric-card-count
  "The number of unarchived metric Cards the current user can read."
  []
  (t2/count :model/Card {:where (visible-metric-cards-where)}))

(mu/defn visible-metric-cards-page
  "Up to `limit` id, name, description, and Collection id rows from `offset` of the unarchived metric Cards the
  current user can read, in name order."
  [limit  :- ms/PositiveInt
   offset :- ms/IntGreaterThanOrEqualToZero]
  (t2/select [:model/Card :id :name :description :collection_id]
             {:where    (visible-metric-cards-where)
              :order-by [[:name :asc]]
              :limit    limit
              :offset   offset}))

(mu/defn metric-card
  "The metric Card with `id`, or nil."
  [id :- ::lib.schema.id/card]
  (t2/select-one :model/Card :id id :type "metric"))

(mu/defn metric-cards-by-ids
  "The metric Cards with `ids`."
  [ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched #(t2/select :model/Card :id [:in %] :type "metric") ids))

(mu/defn measures-by-ids
  "The Measures with `ids`."
  [ids :- [:sequential ::lib.schema.id/measure]]
  (mdb/select-batched #(t2/select :model/Measure :id [:in %]) ids))

(mu/defn fields-with-columns
  "The id and `columns` of the Fields with `field-ids`."
  [columns   :- [:sequential :keyword]
   field-ids :- [:set ::lib.schema.id/field]]
  (mdb/select-batched #(t2/select (into [:model/Field :id] columns) :id [:in %]) field-ids))

(mu/defn field
  "The Field with `field-id`, or nil."
  [field-id :- ::lib.schema.id/field]
  (t2/select-one :model/Field :id field-id))

(mu/defn curated-metric-card-ids :- [:maybe [:sequential ::lib.schema.id/card]]
  "Up to `limit` ids above `after-id` of the metric Cards that store a curated dimension list, in ascending order, or
  nil when there are none."
  [after-id :- ms/IntGreaterThanOrEqualToZero
   limit    :- ms/PositiveInt]
  (t2/select-fn-vec :id [:model/Card :id] {:where    [:and
                                                      [:= :type "metric"]
                                                      [:not= :curated_dimensions nil]
                                                      [:> :id after-id]]
                                           :order-by [[:id :asc]]
                                           :limit    limit}))

(mu/defn curated-dimensions-by-card-id :- [:map-of ::lib.schema.id/card ::lib-metric.schema/curated-dimensions]
  "The curated dimension list of each of the Cards with `ids` that stores one, by id."
  [ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched-map #(t2/select-pk->fn :curated_dimensions [:model/Card :id :curated_dimensions]
                                             :id [:in %]
                                             {:where [:not= :curated_dimensions nil]})
                          ids))

(mu/defn locked-curated-dimensions-by-card-id :- [:map-of ::lib.schema.id/card ::lib-metric.schema/curated-dimensions]
  "The curated dimension list of each of the Cards with `ids` that stores one, by id. The Cards that it returns stay
  locked for update until the transaction ends."
  [ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched-map #(t2/select-pk->fn :curated_dimensions [:model/Card :id :curated_dimensions]
                                             :id [:in %]
                                             {:where [:not= :curated_dimensions nil], :for :update})
                          ids))

(mu/defn collection-ids-by-card-id :- [:map-of ::lib.schema.id/card [:maybe ::lib.schema.id/collection]]
  "The id of the Collection of each of the Cards with `ids`, by Card id: nil for a Card in the root Collection."
  [ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched-map #(t2/select-pk->fn :collection_id [:model/Card :id :collection_id] :id [:in %]) ids))
