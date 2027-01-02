(ns metabase.lib.field.util
  "Some small field-related helper functions which are used from a few different namespaces."
  (:refer-clojure :exclude [mapv not-empty])
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase.lib.join.util :as lib.join.util]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.ref :as lib.ref]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.util :as lib.util]
   [metabase.lib.util.unique-name-generator :as lib.util.unique-name-generator]
   [metabase.util :as u]
   [metabase.util.humanization :as u.humanization]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [mapv not-empty]]))

(mu/defn default-column-display-name :- :string
  "Default undecorated display name for `column`: its `:lib/original-display-name`, `:display-name`, humanized `:name`,
  or stringified `:name`."
  [{field-display-name    :display-name
    field-name            :name
    original-display-name :lib/original-display-name} :- :map]
  (or (not-empty original-display-name)
      (not-empty field-display-name)
      (when (string? field-name)
        (not-empty (u.humanization/name->human-readable-name :simple field-name)))
      (str field-name)))

(mu/defn parent-qualified-name :- :string
  "Returns the `parent.child.leaf` `:name` for a column, walking up `:parent-id` via `metadata-providerable`.
  For top-level fields, returns the column's own name unchanged.

  This is the canonical column-name shape that drivers must produce in query results for nested fields (Mongo
  flattens nested keys this way; sql-jdbc nested-JSON unfolding produces the same shape). Both sides — the lib
  metadata layer (see [[add-parent-column-metadata]]) and the drivers — must agree on this name so the QP can match
  columns across stages. If you ever change the join convention, update both sites."
  [metadata-providerable           :- ::lib.schema.metadata/metadata-providerable
   {:keys [parent-id], :as column} :- ::lib.schema.metadata/column]
  (let [own-name ((some-fn :lib/original-name :name) column)]
    (loop [pid   parent-id
           seen  (cond-> #{} (:id column) (conj (:id column)))
           parts (list own-name)]
      (if-let [parent (and pid (not (contains? seen pid)) (lib.metadata/field metadata-providerable pid))]
        (recur (:parent-id parent)
               (cond-> seen (:id parent) (conj (:id parent)))
               (conj parts ((some-fn :lib/original-name :name) parent)))
        (str/join "." parts)))))

(mu/defn add-parent-column-metadata :- ::lib.schema.metadata/column
  "Populate nested ancestor `:name`, `:nfc-path`, `:display-name`, and `:lib/original-display-name` when `column` has a
  resolvable `:parent-id` chain."
  [metadata-providerable           :- ::lib.schema.metadata/metadata-providerable
   {:keys [parent-id], :as column} :- ::lib.schema.metadata/column]
  (let [own-name         ((some-fn :lib/original-name :name) column)
        own-display-name (default-column-display-name column)]
    (loop [pid           parent-id
           seen          (cond-> #{} (:id column) (conj (:id column)))
           ancestor-cols ()]
      (if-let [parent (and pid (not (contains? seen pid)) (lib.metadata/field metadata-providerable pid))]
        (recur (:parent-id parent)
               (cond-> seen (:id parent) (conj (:id parent)))
               (conj ancestor-cols parent))
        (if (seq ancestor-cols)
          (let [ancestor-names   (mapv #((some-fn :lib/original-name :name) %) ancestor-cols)
                nested-display   (str/join ": " (concat (keep (some-fn :lib/original-display-name :display-name)
                                                              ancestor-cols)
                                                        [own-display-name]))
                qualified-name   (str/join "." (conj ancestor-names own-name))]
            (assoc column
                   :name                      qualified-name
                   :nfc-path                  ancestor-names
                   :display-name              nested-display
                   :lib/original-display-name nested-display))
          column)))))

(mu/defn prepare-table-field :- ::lib.schema.metadata/column
  "Initialize table-level alias and display-name keys on a raw Field `column` from a metadata provider."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   column                :- ::lib.schema.metadata/column]
  (let [base-display-name (default-column-display-name column)]
    (->> (assoc column
                :lib/source                :source/table-defaults
                :lib/source-column-alias   (:name column)
                :lib/original-name         ((some-fn :lib/original-name :name) column)
                :lib/original-display-name base-display-name
                :display-name              base-display-name)
         (add-parent-column-metadata metadata-providerable))))

(mu/defn fk-join-display-name :- [:maybe :string]
  "Human-readable join prefix for an implicit join via `fk-field-id`, falling back to `table-id` when the FK field is
  absent from `metadata-providerable`."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   fk-field-id           :- [:maybe ::lib.schema.id/field]
   table-id              :- [:maybe [:or ::lib.schema.id/table [:re #"^card__\d+$"]]]]
  (when fk-field-id
    (if-let [fk-field (lib.metadata/field metadata-providerable fk-field-id)]
      (-> (add-parent-column-metadata metadata-providerable fk-field)
          default-column-display-name
          lib.util/strip-id)
      (when-let [table-or-card (and table-id (lib.metadata/table-or-card metadata-providerable table-id))]
        (or (:display-name table-or-card)
            (some->> (:name table-or-card)
                     (u.humanization/name->human-readable-name :simple)))))))

(mu/defn inherited-column? :- :boolean
  "Is the `column` coming directly from a card, a native query, or a previous query stage?"
  [column :- ::lib.schema.metadata/column]
  (some? (#{:source/card :source/native :source/previous-stage} (:lib/source column))))

(mu/defn inherited-column-name :- [:maybe :string]
  "If the field ref for this `column` should be name-based, returns the name used in the field ref.

  `column` SHOULD BE METADATA RELATIVE TO THE CURRENT STAGE WHERE YOU ARE ADDING THE REF!!!!!!

  Field name refs should use the `:lib/source-column-alias`, e.g.

    [:field {} \"WHATEVER\"]

  which should be the same as the `:lib/desired-column-alias` the previous stage or (last stage of the) join that it
  came from."
  [column :- ::lib.schema.metadata/column]
  (when (inherited-column? column)
    ((some-fn
      ;; broken field refs never use `:lib/source-column-alias`.
      (case lib.ref/*ref-style*
        :ref.style/default                  :lib/source-column-alias
        :ref.style/broken-legacy-qp-results (constantly nil))
      ;; if this is missing for some reason then fall back to `:name` -- probably wrong, but maybe not and it might
      ;; still work.
      :name)
     column)))

(mu/defn add-deduplicated-names :- [:or
                                    ;; zero-arity: transducer
                                    fn?
                                    ;; one-arity
                                    [:sequential
                                     [:merge
                                      ::lib.schema.metadata/column
                                      [:map
                                       [:lib/deduplicated-name :string]]]]]
  "Add `:lib/original-name` and `:lib/deduplicated-name` to columns if they don't already have them.

  The zero arity is a transducer version."
  ([]
   (let [deduplicated-name-fn (lib.util.unique-name-generator/non-truncating-unique-name-generator)]
     (map (fn [col]
            (assoc col
                   :lib/original-name     ((some-fn :lib/original-name :name) col)
                   :lib/deduplicated-name (deduplicated-name-fn ((some-fn :lib/deduplicated-name :name) col)))))))

  ([cols :- [:sequential ::lib.schema.metadata/column]]
   (into []
         (add-deduplicated-names)
         cols)))

(mu/defn add-source-and-desired-aliases-xform :- fn?
  "Transducer to add `:lib/source-column-alias`, `:lib/desired-column-alias`, `:lib/original-name`, and
  `:lib/deduplicated-name` to a sequence of columns.

    (into [] (add-unique-names-xform) cols)"
  ([query :- ::lib.schema/query]
   ;; do not truncate really long aliases coming back from native queries, if the native query returned it then
   ;; presumably it's ok with the database that ran the query and we need to use the original name to refer back
   ;; to it in subsequent stages.
   ;;
   ;; source alias can be the original name altho I can't really think of a good case for using it in a native
   ;; query. Thus for something like
   ;;
   ;;    SELECT x, x
   ;;
   ;; then:
   ;;
   ;;    | :lib/source-column-alias | :lib/desired-column-alias |
   ;;    |--------------------------+---------------------------|
   ;;    |                        x |                         x |
   ;;    |                        x |                       x_2 |
   ;;
   (let [unique-name-generator (if (lib.util/native-stage? query -1)
                                 (lib.util.unique-name-generator/non-truncating-unique-name-generator)
                                 (lib.util.unique-name-generator/unique-name-generator))]
     (add-source-and-desired-aliases-xform query unique-name-generator)))

  ([metadata-providerable :- ::lib.metadata.protocols/metadata-providerable
    unique-name-fn        :- :metabase.lib.util.unique-name-generator/unique-name-generator]
   (comp (add-deduplicated-names)
         (map (fn [col]
                (let [source-alias  ((some-fn :lib/source-column-alias :lib/original-name :name) col)
                      desired-alias (unique-name-fn
                                     (lib.join.util/desired-alias metadata-providerable col))]
                  (assoc col
                         :lib/source-column-alias  source-alias
                         :lib/desired-column-alias desired-alias)))))))

(mu/defn update-keys-for-col-from-previous-stage :- [:map
                                                     [:lib/type [:= :metadata/column]]]
  "Transition `col`'s current-stage metadata keys into previous-stage keys across a stage boundary."
  [col :- ::lib.schema.metadata/column.map]
  (let [join-display-name (or (:lib/join-display-name col)
                              (:lib/original-join-display-name col)
                              (:lib/join-alias col))
        temporal-unit     (:lib/temporal-unit col)
        inherited-unit    (if (and temporal-unit (not= temporal-unit :default))
                            temporal-unit
                            (:inherited-temporal-unit col))]
    (-> col
        (set/rename-keys {:fk-field-id         :lib/original-fk-field-id
                          :fk-field-name       :lib/original-fk-field-name
                          :fk-join-alias       :lib/original-fk-join-alias
                          :lib/expression-name :lib/original-expression-name
                          :lib/binning         :lib/original-binning
                          :lib/join-alias      :lib/original-join-alias})
        (dissoc :lib/temporal-unit
                :lib/join-display-name
                :lib/original-effective-type)
        (u/assoc-dissoc :inherited-temporal-unit inherited-unit)
        (u/assoc-dissoc :lib/original-join-display-name join-display-name)
        (assoc :lib/breakout?             false
               :lib/original-name         ((some-fn :lib/original-name :name) col)
               :lib/original-display-name (default-column-display-name col)
               ;; desired-column-alias in previous stage => source-column-alias in next stage
               :lib/source-column-alias   ((some-fn :lib/desired-column-alias :lib/source-column-alias :name) col)
               :lib/source                :source/previous-stage)
        ;; Native sandboxes need special handling for any type coercions set on the sandboxed table's fields.
        ;; The columns first appear in the native stage, but we need to propagate the coercion metadata to the next
        ;; stage so it gets applied in MBQL. After that first propagation, it should always be removed to prevent
        ;; double-coercion. See QUE2-376.
        (dissoc :qp/native-sandbox-column.propagate-coercion?)
        (cond-> (not (:qp/native-sandbox-column.propagate-coercion? col))
          (dissoc :qp/native-sandbox-column.force-coercion-strategy))
        ;; Remove `:lib/desired-column-alias` so it is recalculated for the current stage, while keeping
        ;; `:lib/deduplicated-name` for subsequent deduplicated-name resolution.
        (dissoc :lib/desired-column-alias))))
