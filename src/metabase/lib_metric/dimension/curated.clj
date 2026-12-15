(ns metabase.lib-metric.dimension.curated
  "The curated dimension list of a metric: the dimensions that a user or an import chose, in the form the app DB
  stores them. An entry names its column with a column key and holds what was chosen for the dimension; see
  `:metabase.lib-metric.schema/curated-dimension`. A metric with no curated list has its default list.

  The functions here are pure. The computed pairs they take come from
  [[metabase.lib-metric.dimension.jvm/compute-dimension-pairs]], which gives each pair its column key."
  (:require
   [medley.core :as m]
   [metabase.lib-metric.dimension :as lib-metric.dimension]
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.performance :as perf]))

(mr/def ::dimension-list
  "A dimension list as readers use it: the dimensions, and the mapping of each active one to a column."
  [:map
   [:dimensions         [:sequential ::lib-metric.schema/persisted-dimension]]
   [:dimension-mappings [:sequential ::lib-metric.schema/dimension-mapping]]])

(mr/def ::keyed-pair
  "A computed pair that has the column key of its column."
  [:merge
   ::lib-metric.schema/computed-pair
   [:map [:column-key ::lib-metric.schema/column-key]]])

(mu/defn curated-dimension-key :- ::lib-metric.schema/column-key
  "The column key of `curated-dimension`: the keys that name its column."
  [curated-dimension :- ::lib-metric.schema/curated-dimension]
  (perf/select-keys curated-dimension [:column :fk :join-alias]))

(mu/defn pair->curated-dimension :- ::lib-metric.schema/curated-dimension
  "The curated dimension for the column of `pair`, with the id and the name of the pair's dimension. It holds nothing
  that a user sets, so it shows the column's own display name."
  [{:keys [dimension], pair-key :column-key} :- ::keyed-pair]
  (assoc pair-key
         :id   (:id dimension)
         :name (:name dimension)))

(def ^:private chosen-keys
  "The keys of a curated dimension that hold what a user or an import chose for it, besides its name."
  [:display-name :description :default-temporal-unit :default])

(mu/defn- active-dimension :- ::lib-metric.schema/persisted-dimension
  "The dimension that `curated-dimension` resolves to with `pair`, the computed pair of its column."
  [curated-dimension :- ::lib-metric.schema/curated-dimension
   pair              :- ::keyed-pair]
  (-> (:dimension pair)
      (assoc :id     (:id curated-dimension)
             :name   (:name curated-dimension)
             :status :status/active)
      (merge (perf/select-keys curated-dimension chosen-keys))))

(mu/defn- orphaned-dimension :- ::lib-metric.schema/persisted-dimension
  "The dimension that `curated-dimension` resolves to when its column cannot be found."
  [curated-dimension :- ::lib-metric.schema/curated-dimension]
  (-> (perf/select-keys curated-dimension (into [:id :name] chosen-keys))
      (assoc :status         :status/orphaned
             :status-message (lib-metric.dimension/orphaned-status-message curated-dimension))))

(mu/defn resolve-curated-dimensions :- ::dimension-list
  "The dimension list that `curated-dimensions` resolve to against `pairs`, the computed pairs of the metric's query:
  one dimension for each entry, in order and with the entry's id.

  An entry whose column key matches a pair gets the column's properties and a mapping to it, overlaid with what the
  entry holds. An entry that matches none is orphaned: it has only what the entry holds, and no mapping.

  `pairs` need to hold a column reachable through a foreign key only when an entry names that foreign key."
  [curated-dimensions :- ::lib-metric.schema/curated-dimensions
   pairs              :- [:sequential ::keyed-pair]]
  (let [key->pair (m/index-by :column-key pairs)]
    (reduce (fn [dimension-list curated-dimension]
              (if-let [pair (get key->pair (curated-dimension-key curated-dimension))]
                (-> dimension-list
                    (update :dimensions conj (active-dimension curated-dimension pair))
                    (update :dimension-mappings conj (assoc (:mapping pair) :dimension-id (:id curated-dimension))))
                (update dimension-list :dimensions conj (orphaned-dimension curated-dimension))))
            {:dimensions [], :dimension-mappings []}
            curated-dimensions)))

;;; Edits. Each takes a curated list and returns the edited one.

(mu/defn add-curated-dimensions :- ::lib-metric.schema/curated-dimensions
  "`curated-dimensions` with `additions` at the end, leaving out an addition whose id the list already has."
  [curated-dimensions :- ::lib-metric.schema/curated-dimensions
   additions          :- ::lib-metric.schema/curated-dimensions]
  (let [existing-id? (into #{} (map :id) curated-dimensions)]
    (into (vec curated-dimensions) (remove (comp existing-id? :id)) additions)))

(mu/defn remove-curated-dimensions :- ::lib-metric.schema/curated-dimensions
  "`curated-dimensions` without the entries whose id is among `ids`."
  [curated-dimensions :- ::lib-metric.schema/curated-dimensions
   ids                :- [:sequential ::lib-metric.schema/dimension-id]]
  (into [] (remove (comp (set ids) :id)) curated-dimensions))

(mu/defn reorder-curated-dimensions :- ::lib-metric.schema/curated-dimensions
  "`curated-dimensions` in the order of `ids`. The entries that `ids` leaves out follow, in their own order."
  [curated-dimensions :- ::lib-metric.schema/curated-dimensions
   ids                :- [:sequential ::lib-metric.schema/dimension-id]]
  (let [position (into {} (map-indexed (fn [i id] [id i])) ids)
        unlisted (count ids)]
    ;; `sort-by` is stable, so the unlisted entries keep their order.
    (vec (sort-by #(get position (:id %) unlisted) curated-dimensions))))

(mu/defn update-curated-dimension :- ::lib-metric.schema/curated-dimensions
  "`curated-dimensions` with `updates` applied to the entry with `id`. `updates` may hold:

  - `:display-name`, a new display name;
  - `:description`, a new description, or nil to remove it;
  - `:default-temporal-unit`, a new unit, or nil to remove it;
  - `:pair`, the computed pair of another column: the entry then names that column, and takes its name."
  [curated-dimensions :- ::lib-metric.schema/curated-dimensions
   id                 :- ::lib-metric.schema/dimension-id
   {:keys [display-name pair] :as updates}
   :- [:map
       [:display-name          {:optional true} [:maybe :string]]
       [:description           {:optional true} [:maybe :string]]
       [:default-temporal-unit {:optional true} [:maybe :keyword]]
       [:pair                  {:optional true} [:maybe ::keyed-pair]]]]
  (let [set-or-remove (fn [curated-dimension k]
                        (cond
                          (not (contains? updates k)) curated-dimension
                          (some? (get updates k))     (assoc curated-dimension k (get updates k))
                          :else                       (dissoc curated-dimension k)))]
    (perf/mapv (fn [curated-dimension]
                 (if (not= id (:id curated-dimension))
                   curated-dimension
                   (cond-> (-> curated-dimension
                               (set-or-remove :description)
                               (set-or-remove :default-temporal-unit))
                     (some? display-name) (assoc :display-name display-name)
                     pair                 (-> (dissoc :column :fk :join-alias)
                                              (merge (:column-key pair))
                                              (assoc :name (-> pair :dimension :name))))))
               curated-dimensions)))

(mu/defn set-default-curated-dimension :- ::lib-metric.schema/curated-dimensions
  "`curated-dimensions` with the entry with `id` as the only default dimension, or with none when `id` is nil."
  [curated-dimensions :- ::lib-metric.schema/curated-dimensions
   id                 :- [:maybe ::lib-metric.schema/dimension-id]]
  (perf/mapv (fn [curated-dimension]
               (if (and id (= id (:id curated-dimension)))
                 (assoc curated-dimension :default true)
                 (dissoc curated-dimension :default)))
             curated-dimensions))

;;; Converting a list stored in the earlier format, which held each dimension with a copy of its column's properties
;;; and a mapping to a field reference.

(mu/defn- target-column-key :- ::lib-metric.schema/column-key
  "The column key for `target`, the field reference of a stored mapping, from the names of its Fields, for a metric
  whose columns cannot be computed. `field-name` gives the name of a Field from its id, or nil when the Field is gone."
  [dimension  :- ::lib-metric.schema/persisted-dimension
   [_tag {:keys [source-field source-field-name join-alias source-field-join-alias]} id-or-name]
   :- ::lib-metric.schema/dimension-mapping.target
   field-name :- [:=> [:cat ::lib.schema.id/field] [:maybe :string]]]
  (m/assoc-some {:column (or (if (string? id-or-name) id-or-name (field-name id-or-name))
                             (:name dimension)
                             ;; Nothing names the column. The id keeps the key well formed, and matches no column.
                             (:id dimension))}
                ;; When the foreign key Field is gone as well, the key still has to say that the column lives in
                ;; another table: without `:fk` it would name a column of the metric's own table.
                :fk         (when source-field
                              (or source-field-name (field-name source-field) (str "field-" source-field)))
                :join-alias (or join-alias source-field-join-alias)))

(mu/defn stored-dimensions->curated-dimensions :- ::lib-metric.schema/curated-dimensions
  "The curated list that holds the dimensions of a list stored in the earlier format: the same dimensions, in the same
  order and with the same ids. Each entry keeps the stored name, display name, description, default temporal unit and
  default flag. The copied column properties and the status are left out, since they are computed on read.

  The column key of a dimension is that of the pair in `pairs` with the same mapping target. When several pairs share
  the target, as two columns of a Card that are the same Field do, the one with the dimension's name is taken. A
  dimension whose target matches no pair, or that has no mapping, is orphaned in the stored list, and stays orphaned:
  its key names no column (`:column` is the dimension's id), so that no column with the same name takes its place.

  With no `pairs` at all, as when the columns of the metric's query cannot be computed, nothing tells an orphan from
  an active dimension. Each dimension then gets a key from the names of the Fields in its target, which `field-name`
  gives from a Field id, or from its own name when it has no mapping."
  [dimensions :- [:maybe [:sequential ::lib-metric.schema/persisted-dimension]]
   mappings   :- [:maybe [:sequential ::lib-metric.schema/dimension-mapping]]
   pairs      :- [:sequential ::keyed-pair]
   field-name :- [:=> [:cat ::lib.schema.id/field] [:maybe :string]]]
  (let [id->target    (into {} (map (juxt :dimension-id :target)) (reverse mappings))
        target->pairs (group-by #(lib-metric.dimension/field-ref->key (-> % :mapping :target)) pairs)
        columns-known (perf/not-empty pairs)]
    (perf/mapv (fn [{:keys [id], dimension-name :name, :as dimension}]
                 (let [target        (get id->target id)
                       candidates    (when target
                                       (get target->pairs (lib-metric.dimension/field-ref->key target)))
                       pair          (or (m/find-first #(= dimension-name (-> % :dimension :name)) candidates)
                                         (first candidates))
                       dimension-key (cond
                                       pair          (:column-key pair)
                                       columns-known {:column id}
                                       target        (target-column-key dimension target field-name)
                                       :else         {:column (or dimension-name id)})]
                   (-> dimension-key
                       (assoc :id   id
                              :name (or dimension-name (:column dimension-key)))
                       (m/assoc-some :display-name          (:display-name dimension)
                                     :description           (:description dimension)
                                     :default-temporal-unit (:default-temporal-unit dimension)
                                     :default               (when (:default dimension) true)))))
               dimensions)))
