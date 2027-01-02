(ns metabase.lib.field.util
  "Some small field-related helper functions which are used from a few different namespaces."
  (:refer-clojure :exclude [every?])
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase.lib.display-name :as lib.display-name]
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
   [metabase.util.performance :refer [every?]]))

(mu/defn parent-qualified-name :- :string
  "Returns the `parent.child.leaf` `:name` for a column, walking up `:parent-id` via `metadata-providerable`.
  For top-level fields, returns the column's own name unchanged.

  This is the canonical column-name shape that drivers must produce in query results for nested fields (Mongo
  flattens nested keys this way; sql-jdbc nested-JSON unfolding produces the same shape). Both sides — the lib
  metadata layer (see [[add-parent-column-metadata]]) and the drivers — must
  agree on this name so the QP can match columns across stages. If you ever change the join convention, update
  both sites."
  [metadata-providerable           :- ::lib.schema.metadata/metadata-providerable
   {:keys [parent-id], :as column} :- ::lib.schema.metadata/column]
  (let [own-name ((some-fn :lib/original-name :name) column)]
    (if-some [parent (when parent-id (lib.metadata/field metadata-providerable parent-id))]
      (str (parent-qualified-name metadata-providerable parent) \. own-name)
      own-name)))

(mu/defn default-column-display-name :- :string
  "Fallback display name derived from a column's `:display-name` or humanized `:name`."
  [{field-display-name :display-name, field-name :name} :- ::lib.schema.metadata/column.map]
  (or field-display-name
      (u.humanization/name->human-readable-name :simple field-name)))

(mu/defn nested-field-display-name :- [:maybe :string]
  "For a column with `:parent-id`, walk its ancestor Fields in `metadata-providerable` and return
  `\"Grandparent: Parent: Child\"`, or `nil` if any ancestor is missing or has a `nil` `:display-name`."
  [metadata-providerable                      :- ::lib.schema.metadata/metadata-providerable
   {:keys [display-name parent-id], :as _col} :- ::lib.schema.metadata/column]
  (when parent-id
    (loop [field-id parent-id, path (list display-name)]
      (if field-id
        (when-some [parent (lib.metadata/field metadata-providerable field-id)]
          (recur (:parent-id parent) (conj path (:display-name parent))))
        (when (every? some? path)
          (str/join lib.display-name/column-display-name-separator path))))))

(mu/defn add-nested-display-name :- ::lib.schema.metadata/column
  "Populate nested `:display-name` (for `:parent-id` fields) and initialize `:lib/original-display-name` on `column`
  without altering `:name`."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   column                :- ::lib.schema.metadata/column]
  (let [resolved-display-name (or (nested-field-display-name metadata-providerable column)
                                  (default-column-display-name column))]
    (-> column
        (assoc :display-name resolved-display-name)
        (u/assoc-default :lib/original-display-name resolved-display-name))))

(mu/defn add-parent-column-metadata :- ::lib.schema.metadata/column
  "For a nested column (`:parent-id`), add its parent-qualified `:name`, `:nfc-path`, and nested `:display-name`, and
  initialize `:lib/original-display-name`."
  [metadata-providerable             :- ::lib.schema.metadata/metadata-providerable
   {:keys [parent-id], :as metadata} :- ::lib.schema.metadata/column]
  (if-some [parent-metadata (when parent-id (lib.metadata/field metadata-providerable parent-id))]
    (let [{parent-nfc-path     :nfc-path
           parent-display-name :display-name} (add-parent-column-metadata metadata-providerable parent-metadata)
          leaf-display-name ((some-fn :lib/original-display-name :display-name default-column-display-name) metadata)
          new-display-name  (if parent-display-name
                              (str parent-display-name lib.display-name/column-display-name-separator leaf-display-name)
                              leaf-display-name)]
      (assoc metadata
             :name                      (parent-qualified-name metadata-providerable metadata)
             :nfc-path                  (conj (vec parent-nfc-path) (:name parent-metadata))
             :display-name              new-display-name
             :lib/original-display-name new-display-name))
    (let [resolved-display-name (default-column-display-name metadata)]
      (-> metadata
          (u/assoc-default :display-name resolved-display-name)
          (u/assoc-default :lib/original-display-name resolved-display-name)))))

(mu/defn fk-join-display-name :- [:maybe :string]
  "Human-readable join prefix for an implicitly joined column reached via `fk-field-id`."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   fk-field-id           :- [:maybe ::lib.schema.id/field]
   table-id              :- [:maybe [:or ::lib.schema.id/table :string]]]
  (when fk-field-id
    (if-some [fk-field (lib.metadata/field metadata-providerable fk-field-id)]
      (lib.util/strip-id
       (or (nested-field-display-name metadata-providerable fk-field)
           (default-column-display-name fk-field)))
      (when-some [table-or-card (and table-id (lib.metadata/table-or-card metadata-providerable table-id))]
        (or (:display-name table-or-card)
            (if (= (:lib/type table-or-card) :metadata/card)
              (:name table-or-card)
              (some->> (:name table-or-card) (u.humanization/name->human-readable-name :simple))))))))

(mu/defn current-stage-join-prefix :- [:maybe :string]
  "Join prefix for `column` when it was joined in the current stage, or `nil` if it was not joined in this stage."
  [column :- ::lib.schema.metadata/column.map]
  (or (:lib/join-display-name column)
      (:lib/join-alias column)))

(mu/defn strip-expression-field-ids :- ::lib.schema.metadata/column.map
  "Remove `:id` and `:table-id` from `column` when it comes from a custom expression."
  [column :- ::lib.schema.metadata/column.map]
  (cond-> column
    (or (= (:lib/source column) :source/expressions)
        (some? (:lib/original-expression-name column)))
    (dissoc :id :table-id)))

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

(defn- finalize-display-names-for-next-stage
  [col]
  (let [join-prefix     (current-stage-join-prefix col)
        add-join-prefix (fn [s]
                          (let [prefix (when join-prefix
                                         (str join-prefix lib.display-name/join-display-name-separator))]
                            (if (and prefix s (not (str/starts-with? s prefix)))
                              (str prefix s)
                              s)))
        exported-name   (cond
                          (:lib/display-name-overridden? col)
                          (:display-name col)

                          (:lib/long-display-name col)
                          (:lib/long-display-name col)

                          :else
                          (add-join-prefix
                           (or (:display-name col)
                               (:lib/source-display-name col)
                               (:lib/original-display-name col)
                               (default-column-display-name col))))]
    (-> col
        (u/assoc-default :lib/original-display-name (default-column-display-name col))
        (assoc :display-name            exported-name
               :lib/source-display-name exported-name)
        (dissoc :lib/join-display-name
                :lib/long-display-name
                :lib/display-name-overridden?
                :lib/ref-display-name))))

(mu/defn update-keys-for-col-from-previous-stage :- [:map
                                                     [:lib/type [:= :metadata/column]]]
  "For a column that came from a previous stage, finalize its `:long` display names at the stage boundary and rename
  current-stage keys (such as `:lib/join-alias` and `:lib/expression-name`) to their prior-stage equivalents
  (`:lib/original-join-alias` and `:lib/original-expression-name`)."
  [col :- ::lib.schema.metadata/column.map]
  (-> col
      finalize-display-names-for-next-stage
      (set/rename-keys {:fk-field-id         :lib/original-fk-field-id
                        :fk-field-name       :lib/original-fk-field-name
                        :fk-join-alias       :lib/original-fk-join-alias
                        :lib/expression-name :lib/original-expression-name
                        :lib/binning         :lib/original-binning
                        :lib/temporal-unit   :inherited-temporal-unit
                        :lib/join-alias      :lib/original-join-alias})
      (assoc :lib/breakout? false
             :lib/original-name ((some-fn :lib/original-name :name) col)
             ;; desired-column-alias in previous stage => source column alias in next stage
             :lib/source-column-alias ((some-fn :lib/desired-column-alias :lib/source-column-alias :name) col)
             :lib/source :source/previous-stage)
      ;; Native sandboxes need special handling for any type coercions set on the sandboxed table's fields.
      ;; The columns first appear in the native stage, but we need to propagate the coercion metadata to the next stage
      ;; so it gets applied in MBQL. After that first propagation, it should always be removed to prevent
      ;; double-coercion. So sandboxing middleware sets two fields on the metadata: a flag, and the coercion strategy.
      ;; If the input column has both set, we propagate the strategy into the next stage. The flag is never propagated,
      ;; so the coercion strategy only reaches one stage after the native sandbox, as desired! See QUE2-376.
      (dissoc :qp/native-sandbox-column.propagate-coercion?)
      (cond-> #_col
       (not (:qp/native-sandbox-column.propagate-coercion? col))
        (dissoc :qp/native-sandbox-column.force-coercion-strategy))
      ;;
      ;; Remove `:lib/desired-column-alias`, which needs to be recalculated in the context
      ;; of what is returned by the current stage, to prevent any confusion; its value is likely wrong now and we
      ;; don't want people to get confused by them. `visible-columns` is not supposed to return it, since we can't
      ;; know their value without knowing what is actually returned.
      ;;
      ;; we should OTOH keep `:lib/deduplicated-name`, because this is used to calculate subsequent deduplicated
      ;; names, see [[metabase.lib.stage-test/return-correct-deduplicated-names-test]] for an example.
      (dissoc :lib/desired-column-alias
              :lib/original-effective-type)))
