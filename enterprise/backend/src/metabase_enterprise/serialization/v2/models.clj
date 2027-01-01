(ns metabase-enterprise.serialization.v2.models
  "The models serialization exports, by kind.")

(def data-model
  "Schema model types"
  [:model/Database
   :model/Dimension
   :model/Field
   :model/FieldUserSettings
   :model/Measure
   :model/MeasureTest
   :model/Segment
   :model/SegmentTest
   :model/Table
   :model/TableUserSettings
   :model/Channel])

(def data-model-in-collection
  "Data model types that can be found in collections (via published tables), extracted by ID when discovered via
   descendants even if no-data-model is set."
  [:model/Table
   :model/TableUserSettings
   :model/Field
   :model/FieldUserSettings
   :model/Dimension
   :model/Segment
   :model/SegmentTest
   :model/MeasureTest
   ;; a dynamic goal in viz settings can name a Measure
   :model/Measure])

(def content
  "Content model types"
  [:model/Action
   :model/Card
   :model/Collection
   :model/Dashboard
   :model/Document
   :model/Glossary
   :model/HttpService
   :model/NativeQuerySnippet
   :model/Timeline])

(def elidable-content-models
  "Content models a reference may name without the target being in the archive or the destination. Such references
  are dropped on import instead of failing the load."
  #{:model/Timeline})

(def exported-models
  "The list of all models exported by serialization by default. Used for production code and by tests."
  (concat data-model
          content
          [:model/ActionTest
           :model/CardTest
           :model/CustomVizPlugin
           :model/DataApp
           :model/EmbeddingTheme
           :model/FieldValues
           :model/Metabot
           :model/OsiAiContext
           :model/PythonLibrary
           :model/Setting
           :model/TestFixture
           :model/TestSuite
           :model/Transform
           :model/TransformJob
           :model/TransformTag
           :model/TransformTest]))
