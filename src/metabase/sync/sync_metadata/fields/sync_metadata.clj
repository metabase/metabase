(ns metabase.sync.sync-metadata.fields.sync-metadata
  "Logic for updating metadata properties of `Field` instances in the application database as needed -- this includes
  the base type, database type, semantic type, and comment/remark (description) properties. This primarily affects
  Fields that were not newly created; newly created Fields are given appropriate metadata when first synced."
  (:require
   [clojure.string :as str]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.schema :as sync.schema]
   [metabase.sync.sync-metadata.crufty :as crufty]
   [metabase.sync.sync-metadata.fields.common :as common]
   [metabase.sync.updates :as sync.updates]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.models.field-user-settings :as field-user-settings]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(defn- normalize-nfc-path
  "Normalize a `nfc-path` to a vector of strings so a driver emitting keywords doesn't churn against the
  JSON-stringified values stored in the application DB."
  [path]
  (some->> path (mapv name)))

(defn- crufty-field? [db field-metadata]
  (crufty/name? (:name field-metadata)
                (some-> db :settings :auto-cruft-columns)))

(defn- compute-new-visibility-type [db field-metadata]
  (if (crufty-field? db field-metadata)
    :details-only
    ;; n.b. if it was auto-crufted in the past, removing it from auto-cruft will NOT make it visible because old
    ;; visibility-type will be :details-only. This only changes things to be hidden. If you want to make it visible
    ;; again, you need to change the visibility-type to :normal via the fields :put api.
    (:visibility-type field-metadata)))

(mu/defn- field-changes :- [:maybe [:map
                                    [:id ::lib.schema.id/field]
                                    [:updates :map]
                                    [:unset {:optional true} [:sequential :keyword]]]]
  "The changes to make to a Metabase Field if any of the info coming back from the DB has changed: base type, database
  type, semantic type, and comments/remarks. `:updates` are the columns to change, and `:unset` the columns whose user
  values to drop from the Field's settings. Nil when nothing changes. Writes nothing."
  [database       :- ::lib.schema.metadata/database
   table          :- ::warehouse-schema.schema/table
   field-metadata :- ::sync.schema/table-metadata-field
   metabase-field :- common/TableMetadataFieldWithID]
  (let [{old-database-type              :database-type
         old-base-type                  :base-type
         old-effective-type             :effective-type
         old-coercion-strategy          :coercion-strategy
         old-field-comment              :field-comment
         old-semantic-type              :semantic-type
         old-database-position          :database-position
         old-position                   :position
         old-pk                         :pk?
         old-database-name              :name
         old-database-default           :database-default
         old-database-is-auto-increment :database-is-auto-increment
         old-database-is-generated      :database-is-generated
         old-database-is-nullable       :database-is-nullable
         old-db-partitioned             :database-partitioned
         old-db-required                :database-required
         old-visibility-type            :visibility-type
         old-preview-display            :preview-display
         old-nfc-path                   :nfc-path} metabase-field
        {new-database-type              :database-type
         new-base-type                  :base-type
         new-field-comment              :field-comment
         new-database-position          :database-position
         new-database-name              :name
         new-pk                         :pk?
         new-database-default           :database-default
         new-database-is-auto-increment :database-is-auto-increment
         new-database-is-generated      :database-is-generated
         new-database-is-nullable       :database-is-nullable
         new-db-partitioned             :database-partitioned
         new-db-required                :database-required
         new-json-unfolding             :json-unfolding
         new-nfc-path                   :nfc-path} field-metadata
        new-visibility-type             (compute-new-visibility-type database field-metadata)
        new-database-is-auto-increment  (boolean new-database-is-auto-increment)
        new-db-required                 (boolean new-db-required)
        new-database-type               (or new-database-type "NULL")
        new-semantic-type               (common/semantic-type field-metadata)

        new-db-type?
        (not= old-database-type new-database-type)

        new-base-type?
        (not= old-base-type new-base-type)

        ;; `json_unfolding` is set when a Field is created, so set it also when an existing Field becomes JSON
        becomes-json?
        (and (isa? new-base-type :type/JSON)
             (not (isa? old-base-type :type/JSON))
             (some? new-json-unfolding))

        new-semantic-type?
        (and (nil? old-semantic-type)
             (not= old-semantic-type new-semantic-type))

        new-comment?
        (and (str/blank? old-field-comment)
             (not (str/blank? new-field-comment)))

        new-database-position?
        (not= old-database-position new-database-position)

        ;; these fields are paired by by metabase.sync.sync-metadata.fields.common/canonical-name, so if they are
        ;; different they have the same canonical representation (lower-casing at the moment).
        new-name? (not= old-database-name new-database-name)

        new-pk?                  (not= old-pk new-pk)
        new-db-default?          (not= old-database-default new-database-default)
        new-db-auto-incremented? (not= old-database-is-auto-increment new-database-is-auto-increment)
        new-db-generated?        (not= old-database-is-generated new-database-is-generated)
        new-db-nullable?         (not= old-database-is-nullable new-database-is-nullable)
        new-db-partitioned?      (not= new-db-partitioned old-db-partitioned)
        new-db-required?           (not= old-db-required new-db-required)
        ;; metadata with no visibility type, as for most columns, has no opinion on it
        new-visibility-type?       (and (some? new-visibility-type)
                                        (not= old-visibility-type new-visibility-type))
        new-nfc-path?              (not= (normalize-nfc-path old-nfc-path)
                                         (normalize-nfc-path new-nfc-path))
        ;; set preview_display=false for crufty fields (prevents FieldValues from being created)
        is-crufty?                 (crufty-field? database field-metadata)
        set-preview-display-false? (and is-crufty? old-preview-display)

        healing-effective-type?
        (and (not new-base-type?)
             (nil? old-coercion-strategy)
             (some? old-effective-type)
             (not= old-effective-type new-base-type))

        unset-columns
        (cond
          (and new-base-type? (not= old-base-type :type/*)) [:effective_type :coercion_strategy :semantic_type]
          healing-effective-type?                          [:effective_type :coercion_strategy])

        ;; calculate combined updates
        updates
        (merge
         (when new-db-type?
           (log/infof "Database type of %s has changed from '%s' to '%s'."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-database-type
                      new-database-type)
           {:database_type new-database-type})
         (when new-base-type?
           (log/infof "Base type of %s has changed from '%s' to '%s'. This field will be refingerprinted and analyzed."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-base-type
                      new-base-type)
           {:base_type           new-base-type
            :effective_type      new-base-type
            :coercion_strategy   nil
            ;; reset fingerprint version so this field will get re-fingerprinted and analyzed
            :fingerprint_version 0
            :fingerprint         nil
            :fingerprint_origin  nil
            ;; semantic type needs to be set to nil so that the fingerprinter can re-infer it during analysis
            :semantic_type       nil})
         (when becomes-json?
           {:json_unfolding new-json-unfolding})
         (when healing-effective-type?
           (log/warnf "Healing %s: effective_type %s ≠ base_type %s with no coercion_strategy. Resetting effective_type to match base_type."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-effective-type
                      new-base-type)
           {:effective_type new-base-type})
         (when new-semantic-type?
           (log/infof "Semantic type of %s has changed from '%s' to '%s'."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-semantic-type
                      new-semantic-type)
           {:semantic_type new-semantic-type})
         (when new-comment?
           (log/infof "Comment has been added for %s."
                      (common/field-metadata-name-for-logging table metabase-field))
           {:description new-field-comment})
         (when new-database-position?
           (log/infof "Database position of %s has changed from '%s' to '%s'."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-database-position
                      new-database-position)
           {:database_position new-database-position})
         (when (and (= (:field_order table) :database)
                    (not= old-position new-database-position))
           (log/infof "Position of %s has changed from '%s' to '%s'."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-position
                      new-database-position)
           {:position new-database-position})
         (when new-name?
           (log/infof "Name of %s has changed from '%s' to '%s'."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-database-name
                      new-database-name)
           {:name new-database-name})
         (when new-pk?
           ;; this guard avoids spamming logs with pk changes when people first upgrade to support database_is_pk
           (when (or ;; if we have any value for the old database_is_pk we have upgraded already, and can log regardless
                  (some? old-pk)
                  ;; otherwise, log only if logical pk status has changed
                  (not= new-pk (= old-semantic-type :type/PK)))
             (log/infof "Database pk of %s has changed from '%s' to '%s'"
                        (common/field-metadata-name-for-logging table metabase-field)
                        old-pk
                        new-pk))
           {:database_is_pk new-pk})
         (when new-db-auto-incremented?
           (log/infof "Database auto incremented of %s has changed from '%s' to '%s'."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-database-is-auto-increment
                      new-database-is-auto-increment)
           {:database_is_auto_increment new-database-is-auto-increment})
         (when new-db-generated?
           (log/infof "Database generated of %s has changed from '%s' to '%s'."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-database-is-generated
                      new-database-is-generated)
           {:database_is_generated new-database-is-generated})
         (when new-db-nullable?
           (log/infof "Database nullable of %s has changed from '%s' to '%s'."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-database-is-nullable
                      new-database-is-nullable)
           {:database_is_nullable new-database-is-nullable})
         (when new-db-default?
           (log/infof "Database default of %s has changed from '%s' to '%s'."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-database-default
                      new-database-default)
           {:database_default new-database-default})
         (when new-db-partitioned?
           (log/infof "Database partitioned of %s has changed from '%s' to '%s'."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-db-partitioned
                      new-db-partitioned)
           {:database_partitioned new-db-partitioned})
         (when new-db-required?
           (log/infof "Database required of %s has changed from '%s' to '%s'."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-db-required
                      new-db-required)
           {:database_required new-db-required})
         (when new-visibility-type?
           {:visibility_type new-visibility-type})
         (when new-nfc-path?
           (log/infof "NFC path of %s has changed from '%s' to '%s'."
                      (common/field-metadata-name-for-logging table metabase-field)
                      old-nfc-path
                      new-nfc-path)
           {:nfc_path new-nfc-path})
         (when set-preview-display-false?
           {:preview_display false}))]
    (when (seq updates)
      (cond-> {:id (u/the-id metabase-field) :updates updates}
        unset-columns (assoc :unset unset-columns)))))

(declare collect-field-changes)

(mu/defn- nested-field-changes :- [:sequential :map]
  "The [[field-changes]] of all the nested Fields in a `metabase-field`, recursively."
  [database       :- ::lib.schema.metadata/database
   table          :- ::warehouse-schema.schema/table
   field-metadata :- ::sync.schema/table-metadata-field
   metabase-field :- common/TableMetadataFieldWithID]
  (let [nested-fields-metadata (:nested-fields field-metadata)
        metabase-nested-fields (:nested-fields metabase-field)]
    (if (seq metabase-nested-fields)
      (collect-field-changes database table (set nested-fields-metadata) (set metabase-nested-fields))
      [])))

(mu/defn- collect-field-changes :- [:sequential :map]
  "The [[field-changes]] of every 'existing' Field in `our-metadata`, those present in the application database and
  still present in `db-metadata`, with those of their nested Fields."
  [database     :- ::lib.schema.metadata/database
   table        :- ::warehouse-schema.schema/table
   db-metadata  :- [:set ::sync.schema/table-metadata-field]
   our-metadata :- [:set common/TableMetadataFieldWithID]]
  (into []
        (mapcat (fn [metabase-field]
                  (when-let [field-metadata (common/matching-field-metadata metabase-field db-metadata)]
                    (let [changes (field-changes database table field-metadata metabase-field)]
                      (cond-> (nested-field-changes database table field-metadata metabase-field)
                        changes (conj changes))))))
        our-metadata))

(mu/defn- write-field-changes! :- ms/IntGreaterThanOrEqualToZero
  "Write the [[field-changes]] `collected`, with one drop of the user values that no longer apply per distinct set of
  them and one bulk update, and return the number of Fields updated."
  [collected :- [:sequential [:map {:closed true}
                              [:id      ::lib.schema.id/field]
                              [:updates :map]
                              [:unset   {:optional true} [:sequential :keyword]]]]]
  (doseq [[unset changes] (group-by :unset (filter :unset collected))]
    (field-user-settings/unset-field-user-settings-for-fields! (mapv :id changes) unset))
  (sync.updates/update-fields-by-id-unless-user-set! (into {} (map (juxt :id :updates)) collected)))

(mu/defn update-metadata! :- ms/IntGreaterThanOrEqualToZero
  "Make sure things like PK status and base-type are in sync with what has come back from the DB. Recursively updates
  nested Fields. The changes of every Field of the Table are collected first, then written together: one bulk drop of
  the user values that no longer apply and one bulk update, whatever the number of Fields. Returns total number of
  Fields updated."
  [database     :- ::lib.schema.metadata/database
   table        :- ::warehouse-schema.schema/table
   db-metadata  :- [:set ::sync.schema/table-metadata-field]
   our-metadata :- [:set common/TableMetadataFieldWithID]]
  (write-field-changes! (collect-field-changes database table db-metadata our-metadata)))

(mu/defn update-metadata-of-tables! :- ms/IntGreaterThanOrEqualToZero
  "[[update-metadata!]] of each of `entries`, a Table with its `:db-metadata` and `:our-metadata`, writing the changes
  of all their Fields together and returning the number of Fields updated."
  [database :- ::lib.schema.metadata/database
   entries  :- [:sequential [:map {:closed true}
                             [:table        ::warehouse-schema.schema/table]
                             [:db-metadata  [:set ::sync.schema/table-metadata-field]]
                             [:our-metadata [:set common/TableMetadataFieldWithID]]]]]
  (write-field-changes! (into []
                              (mapcat (fn [{:keys [table db-metadata our-metadata]}]
                                        (collect-field-changes database table db-metadata our-metadata)))
                              entries)))
