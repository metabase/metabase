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

(defsetting serialization-entity-folders
  "Where serialization reads entity files: the top-level folders of an export, and those of them that also hold other
  files, each to the name of its entity files. A client reads it to pick the entity files of a repository."
  :type       :json
  :encryption :no
  :visibility :admin
  :setter     :none
  :audit      :never
  :export?    false
  :doc        false
  :getter     (fn []
                {:folders        (sort serialization/legal-top-level-paths)
                 :shared_folders serialization/shared-top-level-paths}))
