(ns metabase-enterprise.serialization.settings
  (:require
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :refer [defsetting]]))

(defsetting serialization-skip-schema-validation
  "Whether to import questions whose queries this Metabase's query schema rejects. Defaults to false."
  :type       :boolean
  :default    false
  :visibility :internal
  :setter     :none
  :audit      :never
  :export?    false
  :doc        (str "On import, Metabase validates every question against the query format this version understands, and refuses "
                   "any it cannot read. Set this to true to skip that validation. "
                   "Skipping it will not necessarily make the import succeed. Import may still fail on a later step."))

(defsetting serialization-entity-files
  "The files serialization reads, as glob patterns relative to the root of an export: the YAML files of each top-level
  folder, or only the entity file of a folder that also holds other files, such as a data app's source. A client reads
  it to pick the entity files of a repository."
  :type       :json
  :encryption :no
  :visibility :admin
  :setter     :none
  :audit      :never
  :export?    false
  :doc        false
  :getter     (fn []
                (sort (for [folder serialization/legal-top-level-paths]
                        (str folder "/**/" (get serialization/shared-top-level-paths folder "*.yaml"))))))
