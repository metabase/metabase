(ns metabase.lib.stage.source
  "The columns that a stage gets from what it is on: the stage before it, a source Card, or a join."
  (:refer-clojure :exclude [not-empty])
  (:require
   [metabase.lib.card :as lib.card]
   [metabase.lib.computed :as lib.computed]
   [metabase.lib.field.util :as lib.field.util]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.calculation :as lib.metadata.calculation]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.join :as lib.schema.join]
   [metabase.lib.util :as lib.util]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [not-empty]]))

(mu/defn- previous-stage-columns :- [:maybe ::lib.metadata.calculation/returned-columns]
  [query                 :- ::lib.schema/query
   stage-number          :- :int
   previous-stage-number :- :int
   options               :- [:maybe [:ref ::lib.metadata.calculation/visible-columns.options]]]
  (let [cols    (lib.metadata.calculation/returned-columns
                 query previous-stage-number (lib.util/query-stage query previous-stage-number) options)
        card-id (:qp/stage-had-source-card (lib.util/query-stage query stage-number))
        card    (when card-id
                  (lib.metadata/card query card-id))]
    (if card
      (into []
            (map #(assoc % :lib/card-id card-id))
            (lib.card/add-card-metadata card (lib.metadata.calculation/returned-columns query card) cols))
      cols)))

(def ^:private cross-stage-xform
  (map lib.field.util/update-keys-for-col-from-previous-stage))

(mu/defn source-columns :- [:maybe ::lib.metadata.calculation/visible-columns]
  "The columns that the stage `stage-number` gets from the stage before it or from its source Card, or nil if it has
  neither, as they are in `stage-number`.

  This is the one place where columns enter a stage from there, and they are final: their display names include what
  was done with them before, such as the name of a join, and columns of a model have its edits, also when the Query
  Processor has replaced the Card with the stages of its query. So nothing that uses them has to know where they are
  from."
  ([query        :- ::lib.schema/query
    stage-number :- :int]
   (source-columns query stage-number nil))

  ([query        :- ::lib.schema/query
    stage-number :- :int
    options      :- [:maybe [:ref ::lib.metadata.calculation/visible-columns.options]]]
   (binding [lib.metadata.calculation/*display-name-style* :long]
     (lib.computed/with-cache-ephemeral* query [::source-columns
                                                (lib.util/canonical-stage-index query stage-number)
                                                (lib.metadata.calculation/cacheable-options options)]
       (fn []
         (not-empty
          (if-some [previous-stage-number (lib.util/previous-stage-number query stage-number)]
            (into [] cross-stage-xform (previous-stage-columns query stage-number previous-stage-number options))
            (when-some [card (some->> (:source-card (lib.util/query-stage query stage-number))
                                      (lib.metadata/card query))]
              (into []
                    (comp cross-stage-xform
                          (map #(assoc % :lib/source :source/card)))
                    (lib.metadata.calculation/returned-columns query stage-number card options))))))))))

(mu/defn join-columns :- [:maybe ::lib.metadata.calculation/visible-columns]
  "The columns that the last stage of `join` returns, as they are in the stage `stage-number` that has the join, but
  without what the join itself adds to them, see [[metabase.lib.join/column-from-join]]."
  ([query        :- ::lib.schema/query
    stage-number :- :int
    join         :- ::lib.schema.join/join]
   (join-columns query stage-number join nil))

  ([query        :- ::lib.schema/query
    stage-number :- :int
    join         :- ::lib.schema.join/join
    options      :- [:maybe [:ref ::lib.metadata.calculation/visible-columns.options]]]
   (into [] cross-stage-xform (lib.metadata.calculation/returned-columns query stage-number join options))))
