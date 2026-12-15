(ns metabase.lib.sequence
  "The column of a stage whose source is a sequence of integers, a `:source-sequence`."
  (:require
   [metabase.lib.metadata.calculation :as lib.metadata.calculation]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.util :as lib.util]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]))

(def default-column-name
  "The name of the column of a `:source-sequence` that doesn't name it."
  "n")

(mu/defn sequence-column-name :- :string
  "The name of the column of `source-sequence`."
  [source-sequence :- ::lib.schema/source-sequence]
  (:column-name source-sequence default-column-name))

(defmethod lib.metadata.calculation/describe-top-level-key-method :source-sequence
  [query stage-number _k]
  (when-let [{row-count :count} (:source-sequence (lib.util/query-stage query stage-number))]
    (i18n/tru "Sequence of {0}" row-count)))

(mu/defn sequence-columns :- [:sequential ::lib.schema.metadata/column]
  "The one column a stage reads from `source-sequence`: an integer, which the stage refers to by its name."
  [source-sequence :- ::lib.schema/source-sequence]
  (let [col-name (sequence-column-name source-sequence)]
    [{:lib/type                :metadata/column
      :name                    col-name
      :display-name            col-name
      :base-type               :type/Integer
      :effective-type          :type/Integer
      :lib/source              :source/sequence
      :lib/source-column-alias col-name
      :lib/original-name       col-name
      :lib/deduplicated-name   col-name}]))
