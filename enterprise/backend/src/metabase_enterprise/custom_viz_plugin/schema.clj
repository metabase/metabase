(ns metabase-enterprise.custom-viz-plugin.schema
  "Malli schemas for the custom-viz-plugin module."
  (:require
   [clojure.string :as str]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::custom-viz-plugin.manifest
  "The `:manifest` column of a CustomVizPlugin, decoded."
  [:map {:closed true}
   [:name     {:optional true} [:maybe :string]]
   [:icon     {:optional true} [:maybe :string]]
   [:metabase {:optional true} [:maybe [:map {:closed true} [:version {:optional true} [:maybe :string]]]]]
   [:sdk      {:optional true} [:maybe [:map {:closed true} [:version {:optional true} [:maybe :string]]]]]])

(mr/def ::custom-viz-plugin.identifier
  "The `:identifier` of a CustomVizPlugin: a non-blank string without `:`, which separates the parts of the
  `custom:<identifier>:<setting id>` viz-settings keys, so an identifier containing it could read another plugin's
  settings."
  [:and
   ms/NonBlankString
   [:fn {:error/message "plugin identifier must not contain \":\""} #(not (str/includes? % ":"))]])

(def ^:private properties
  "The schema of each property of a CustomVizPlugin, with the keys that hydration and serialization add."
  {:id               ms/PositiveInt
   :identifier       ::custom-viz-plugin.identifier
   :display_name     :string
   :status           [:or :keyword :string]
   :error_message    :string
   :bundle           [:or bytes? :string]
   :bundle_hash      :string
   :created_at       ms/TemporalInstant
   :updated_at       ms/TemporalInstant
   :enabled          :boolean
   :icon             :string
   :manifest         ::custom-viz-plugin.manifest
   :metabase_version :string
   :dev_bundle_url   :string
   :serdes/meta      ::models.schema/external-meta
   :files            [:sequential :string]
   ;; a file the YAML lists but its directory lacks is read as nil
   :serdes/resources [:map-of :string [:maybe :string]]})

(mr/def ::custom-viz-plugin.update
  "What an update of a custom viz plugin takes: its `:id` and the columns to change, each optional."
  (mu/map-of
   properties
   {:required         [:id]
    :optional         [:display_name :status :error_message :bundle :bundle_hash :created_at :updated_at :enabled :icon
                       :manifest :metabase_version :dev_bundle_url]
    :optional-not-nil [:identifier]}))

(mr/def ::custom-viz-plugin.create
  "What creating a CustomVizPlugin takes: the columns of an update without the `:id` and the timestamps, and its
  identifier."
  (mu/map-of
   properties
   {:required [:identifier]
    :optional [:display_name :status :error_message :bundle :bundle_hash :enabled :icon :manifest
               :metabase_version :dev_bundle_url]}))

(mr/def ::custom-viz-plugin
  "A CustomVizPlugin as selected from the app DB: every column of `:custom_viz_plugin`."
  ::custom-viz-plugin.update)

(mr/def ::external-custom-viz-plugin
  "A CustomVizPlugin as serialization writes it, with portable references in place of ids, the paths of its bundle
  files, and those files as resources."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    properties
    {:required         [:identifier]
     :optional         [:serdes/meta :serdes/resources]
     :optional-not-nil [:files]})])
