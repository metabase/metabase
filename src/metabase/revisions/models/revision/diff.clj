(ns metabase.revisions.models.revision.diff
  (:require
   [clojure.data :as data]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.log :as log]
   [metabase.util.match :as match]))

(defn- match-1 [k v1 v2 identifier]
  (match/match-one [k v1 v2]
    [:name _ _]
    (deferred-tru "renamed {0} from \"{1}\" to \"{2}\"" identifier v1 v2)

    [:description nil _]
    (deferred-tru "added a description")

    [:description #'some? _]
    (deferred-tru "changed the description")

    [:document _ _]
    (deferred-tru "edited the content")

    [:private true false]
    (deferred-tru "made {0} public" identifier)

    [:private false true]
    (deferred-tru "made {0} private" identifier)

    [:public_uuid _ nil]
    (deferred-tru "made {0} private" identifier)

    [:public_uuid nil _]
    (deferred-tru "made {0} public" identifier)

    [:enable_embedding false true]
    (deferred-tru "enabled embedding")

    [:enable_embedding true false]
    (deferred-tru "disabled embedding")

    [:embedding_type _ _]
    (deferred-tru "changed the embedding type")

    [:parameters _ _]
    (deferred-tru "changed the filters")

    [:embedding_params _ _]
    (deferred-tru "changed the embedding parameters")))

(def data-test-subject-models
  "The model of the subject of a data test, by the key that holds the subject's id."
  {:transform_id :model/Transform
   :card_id      :model/Card
   :action_id    :model/Action
   :segment_id   :model/Segment
   :measure_id   :model/Measure})

(defn- match-2 [k v1 v2 identifier names]
  (match/match-one [k v1 v2]
    [:archived _ after]
    (if after
      (deferred-tru "trashed {0}" identifier)
      (deferred-tru "untrashed {0}" identifier))

    [:collection_position _ _]
    (deferred-tru "changed pin position")

    [:collection_id nil coll-id]
    (deferred-tru "moved {0} to {1}" identifier (if coll-id
                                                  (or (get-in names [:collection-names coll-id])
                                                      (str "#" coll-id))
                                                  (deferred-tru "Our analytics")))

    [:collection_id (prev-coll-id :guard int?) coll-id]
    (deferred-tru "moved {0} from {1} to {2}"
                  identifier
                  (or (get-in names [:collection-names prev-coll-id])
                      (str "#" prev-coll-id))
                  (if coll-id
                    (or (get-in names [:collection-names coll-id])
                        (str "#" coll-id))
                    (deferred-tru "Our analytics")))

    [:visualization_settings _ _]
    (deferred-tru "changed the visualization settings")

    ;;  Card specific
    [:parameter_mappings _ _]
    (deferred-tru "changed the filter mapping")

    [:dataset_query _ _]
    (deferred-tru "modified the query")

    ;; report_card.type
    [:type #{:question "question"} #{:model "model"}]
    (deferred-tru "turned this to a model")

    [:type old new]
    (deferred-tru "type changed from {0} to {1}" old new)

    [:display _ _]
    (deferred-tru "changed the display from {0} to {1}" (name v1) (name v2))

    [:result_metadata _ _]
    (deferred-tru "edited the metadata")

    [:dashboard_id v1 v2]
    (cond
      (and v1 v2) (deferred-tru "moved from dashboard {0} to {1}"
                                (get-in names [:dashboard-names v1])
                                (get-in names [:dashboard-names v2]))
      (nil? v1) (deferred-tru "moved this question into {0}"
                              (get-in names [:dashboard-names v2]))
      (nil? v2) (deferred-tru "moved this question from {0}"
                              (get-in names [:dashboard-names v1])))

    [:width v1 v2]
    (if (and v1 v2)
      (deferred-tru "changed the width setting from {0} to {1}" (name v1) (name v2))
      (deferred-tru "changed the width setting"))

    [:source _ _]
    (deferred-tru "changed the source")

    ;; Data test specific
    [:inputs _ _]
    (deferred-tru "changed the inputs")

    [:expectations _ _]
    (deferred-tru "changed the expectations")

    [:now _ _]
    (deferred-tru "changed the time the test reads as now")

    [(subject-key :guard data-test-subject-models) _ _]
    (let [model (data-test-subject-models subject-key)]
      (deferred-tru "moved {0} from {1} to {2}"
                    identifier
                    (or (get-in names [:subject-names model v1]) (str "#" v1))
                    (or (get-in names [:subject-names model v2]) (str "#" v2))))

    ;;  whenever database_id, query_type, table_id changed,
    ;; the dataset_query will changed so we don't need a description for this
    [#{:table_id :database_id :query_type} _ _]
    nil

    ;; Don't recurse, bail on fallthrough.
    _ nil))

(def ^:private model-diff-strings
  "The description of a change of a key, by model and key, for a key whose meaning in that model differs from its
  meaning in the others."
  {["ActionTest" :parameters] (deferred-tru "changed the parameter values")})

(defn- diff-string [model k v1 v2 identifier names]
  (or (get model-diff-strings [model k])
      (match-1 k v1 v2 identifier)
      (match-2 k v1 v2 identifier names)))

(defn build-sentence
  "Join parts of a sentence together to build a compound one."
  [parts]
  (when (seq parts)
    (cond
      (= (count parts) 1) (str (first parts) \.)
      (= (count parts) 2) (str (first parts) " " (deferred-tru "and")  " " (second parts) \.)
      :else               (str (first parts) ", " (build-sentence (rest parts))))))

(defn ^:private model-str->i18n-str
  [model-str]
  (case model-str
    "Dashboard"     (deferred-tru "Dashboard")
    "Card"          (deferred-tru "Card")
    "Segment"       (deferred-tru "Segment")
    "Measure"       (deferred-tru "Measure")
    "Document"      (deferred-tru "Document")
    "Exploration"   (deferred-tru "Exploration")
    "Transform"     (deferred-tru "Transform")
    "TransformTest" (deferred-tru "Transform test")
    "CardTest"      (deferred-tru "Card test")
    "ActionTest"    (deferred-tru "Action test")
    "SegmentTest"   (deferred-tru "Segment test")
    "MeasureTest"   (deferred-tru "Measure test")))

(defn diff-strings*
  "Create a seq of string describing how `o1` is different from `o2`, naming Collections and Dashboards from `names`.
  The directionality of the statement should indicate that `o1` changed into `o2`."
  [model o1 o2 names]
  (when-let [[before after] (data/diff o1 o2)]
    (let [model-name (try
                       (model-str->i18n-str model)
                       ;; A missing display name costs one untranslated word, not the whole history read.
                       (catch Exception e
                         (log/warnf e "No display name for model %s; the revision description uses the model string" model)
                         model))
          ;; ignore collection_id as part of diff if the dashboard_id has changed
          ;; so that the final diff string doesn't contain two messages about moving
          ks         (cond->> (keys (or after before))
                       (and (= model "Card")
                            (not= (:dashboard_id before) (:dashboard_id after)))
                       (remove #{:collection_id}))]
      (loop [ks               ks
             identifier-count 0
             strings          []]
        (if-not (seq ks)
          strings
          (let [k          (first ks)
                identifier (if (zero? identifier-count) (deferred-tru "this {0}" model-name) (deferred-tru "it"))]
            (if-let [diff-str (diff-string model k (k before) (k after) identifier names)]
              (recur (rest ks) (inc identifier-count) (conj strings diff-str))
              (recur (rest ks) identifier-count strings))))))))
