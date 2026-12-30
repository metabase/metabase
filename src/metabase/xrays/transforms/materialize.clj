(ns metabase.xrays.transforms.materialize
  (:require
   [metabase.collections.models.collection :as collection]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.xrays.db :as xrays.db]))

(mu/defn get-collection :- [:maybe ::lib.schema.id/collection]
  "The id of the Collection named `collection-name` at `location`, by default in the root Collection of automatically
  generated transforms, or nil."
  ([collection-name :- :string]
   (some->> (xrays.db/collection-id-by-name-and-location "Automatically Generated Transforms" "/")
            xrays.db/collection-location-columns
            collection/children-location
            (get-collection collection-name)))
  ([collection-name :- :string
    location        :- :string]
   (xrays.db/collection-id-by-name-and-location collection-name location)))
