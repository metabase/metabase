(ns metabase.serialization.parameters
  "Export and import of the `:parameters` and `:parameter_mappings` of Cards, Dashboards and DashboardCards, in bulk."
  (:require
   [medley.core :as m]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.serialization.mbql :as mbql]
   [metabase.serialization.resolve :as resolve]
   [metabase.util :as u]
   [metabase.util.malli.decoder :as mu.decoder]))

(set! *warn-on-reflection* true)

(defn- walk-export-parameter-mapping
  [visit mapping]
  (-> mapping
      (m/update-existing :card_id #(cond->> % (pos-int? %) (visit :model/Card)))
      (m/update-existing :target #(mbql/walk-export-clause visit %))))

(defn- walk-import-parameter-mapping
  [visit mapping]
  (-> mapping
      (m/update-existing :card_id #(resolve/visit-some :model/Card % visit))
      (m/update-existing :target #(mbql/walk-import-clause visit %))))

(defn walk-export-parameter-mappings
  "The :parameter_mappings field of a `Card` or `DashboardCard`, as a vector of maps, with its ids replaced by what
  `visit` returns for their references, in their stored order; nil for none."
  [visit mappings]
  (some->> mappings (mapv #(walk-export-parameter-mapping visit %))))

(defn walk-import-parameter-mappings
  "The exported :parameter_mappings field with its references replaced by what `visit` returns for them, normalized
  like the stored column; nil for none."
  [visit mappings]
  (some->> mappings
           (mapv #(cond->> (walk-import-parameter-mapping visit %)
                    (not (resolve/collecting? visit)) ((mu.decoder/decoder ::parameters.schema/parameter-mapping))))))

(defn- walk-parameter
  "`parameter` with its references replaced: the Card of its values source by `walk-card`, its `:mappings` by
  `walk-mapping`, and its target and the columns of its values source by `walk-clause`."
  [{:keys [walk-card walk-clause walk-mapping]} parameter]
  (cond-> (-> parameter
              (m/update-existing :target walk-clause)
              (u/update-some :mappings (partial mapv walk-mapping)))
    (map? (:values_source_config parameter))
    (update :values_source_config #(-> %
                                       (m/update-existing :card_id walk-card)
                                       (m/update-existing :value_field walk-clause)
                                       (m/update-existing :label_field walk-clause)))))

(defn- walk-export-parameter
  "A single parameter with its ids replaced by what `visit` returns for their references. A values source pointing at
  a Card that no longer exists has no entity id, so the source is dropped and the parameter falls back to its
  connected fields — the same shape the app produces when the source Card is archived."
  [visit parameter]
  (let [walk (partial walk-parameter {:walk-card    #(cond->> % (pos-int? %) (visit :model/Card))
                                      :walk-clause  #(mbql/walk-export-clause visit %)
                                      :walk-mapping #(walk-export-parameter-mapping visit %)})]
    (if (get-in parameter [:values_source_config :card_id])
      (or (resolve/found-or-nil #(walk parameter))
          (walk (dissoc parameter :values_source_type :values_source_config)))
      (walk parameter))))

(defn- walk-import-parameter
  "A single exported parameter with its references replaced by what `visit` returns for them, normalized like the stored
  column."
  [visit parameter]
  (cond->> (walk-parameter {:walk-card    #(resolve/visit-some :model/Card % visit)
                            :walk-clause  #(mbql/walk-import-clause visit %)
                            :walk-mapping #(walk-import-parameter-mapping visit %)}
                           parameter)
    (not (resolve/collecting? visit)) ((mu.decoder/decoder ::parameters.schema/parameter))))

(defn walk-export-parameters
  "The :parameters field of a `Card` or `Dashboard` with its ids replaced by what `visit` returns for their
  references, in their stored order without the `:position`s that older imports stored; nil for none."
  [visit parameters]
  (some->> parameters (mapv #(walk-export-parameter visit (dissoc % :position)))))

(defn walk-import-parameters
  "The exported :parameters field with its references replaced by what `visit` returns for them, normalized like the
  stored column, in the order of the `:position`s that older exports give every parameter, without them; nil for none."
  [visit parameters]
  (when parameters
    (let [params (mapv #(walk-import-parameter visit %) parameters)]
      (mapv #(dissoc % :position)
            (cond->> params
              (every? :position params) (sort-by :position))))))

(defn export-parameter-mappings
  "Each of the `:parameter_mappings` lists of `xs` exported by [[walk-export-parameter-mappings]], with the database
  ids of all of them resolved in `store` at once."
  [store xs]
  (resolve/export-in-bulk store xs walk-export-parameter-mappings))

(defn import-parameter-mappings
  "Each of the exported `:parameter_mappings` lists of `xs` imported by [[walk-import-parameter-mappings]], with the
  references of all of them resolved in `store` at once."
  [store xs opts]
  (resolve/import-in-bulk store xs opts walk-import-parameter-mappings))

(defn export-parameters
  "Each of the `:parameters` lists of `xs` exported by [[walk-export-parameters]], with the database ids of all of them
  resolved in `store` at once."
  [store xs]
  (resolve/export-in-bulk store xs walk-export-parameters))

(defn import-parameters
  "Each of the exported `:parameters` lists of `xs` imported by [[walk-import-parameters]], with the references of all
  of them resolved in `store` at once."
  [store xs opts]
  (resolve/import-in-bulk store xs opts walk-import-parameters))

(def parameter-mappings-transform
  "A spec transform of `:parameter_mappings` lists, by [[export-parameter-mappings]] and [[import-parameter-mappings]]."
  {:export (fn [store _ xs _] (export-parameter-mappings store xs))
   :import (fn [store _ xs opts] (import-parameter-mappings store xs opts))})

(def parameters-transform
  "A spec transform of `:parameters` lists, by [[export-parameters]] and [[import-parameters]]."
  {:export (fn [store _ xs _] (export-parameters store xs))
   :import (fn [store _ xs opts] (import-parameters store xs opts))})
