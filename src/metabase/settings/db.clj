(ns ^{:instrument/args true} metabase.settings.db
  "Application database queries for the settings module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for model definitions."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(mu/defn setting-value
  "The stored value of the Setting with `setting-key`, or nil."
  [setting-key :- [:or :keyword :string]]
  ;; The key is bound by its name: a keyword left bare compiles to a column, and bound as-is the driver cannot
  ;; convert it.
  (t2/select-one-fn :value :model/Setting :key (name setting-key)))

(mu/defn setting-values-by-key
  "A map of key to stored value for every Setting."
  []
  (t2/select-fn->fn :key :value :model/Setting))

(mu/defn insert-setting!
  "Insert a Setting row for `setting-key` holding `value` and return it."
  [setting-key :- [:or :keyword :string]
   value       :- :string]
  (first (t2/insert-returning-instances! :model/Setting :key (name setting-key) :value value)))

(mu/defn update-setting-value!
  "Set the value of the Setting with `setting-key` to `value`, returning the number updated."
  [setting-key :- [:or :keyword :string]
   value       :- :string]
  ;; `value` is written, not filtered on, so it stays unmarked: the before-update hook encrypts it.
  (t2/update! :model/Setting :key (name setting-key) {:value value}))

(mu/defn delete-setting!
  "Delete the Setting with `setting-key`, returning the number deleted."
  [setting-key :- [:or :keyword :string]]
  (t2/delete! :model/Setting :key (name setting-key)))

(mu/defn insert-settings! :- [:sequential :map]
  "Insert the Setting `rows`, each a key and a value, and return the inserted instances in the order of `rows`."
  [rows :- [:sequential [:map [:key :string] [:value [:maybe :string]]]]]
  (mdb/insert-returning-instances! :model/Setting rows))

(mu/defn update-settings!
  "Apply `rows`, each the key of a Setting and its new value, with one update per distinct value and partition."
  [rows :- [:sequential [:map [:key :string] [:value {:optional true} [:maybe :string]]]]]
  (mdb/update-grouped! :model/Setting rows))

(mu/defn delete-settings! :- :int
  "Delete the Settings with `setting-keys`, returning the number deleted."
  [setting-keys :- [:sequential :string]]
  (mdb/sum-batched mdb/delete-partition-size #(t2/delete! :model/Setting :key [:in %]) setting-keys))

(mu/defn initialize-empty-setting! :- :int
  "Set the already encoded `columns` of the Setting row with `setting-key` if both are empty, returning the number of rows
  updated."
  [setting-key :- :string
   columns     :- [:map [:value :string] [:value_with_aad :string]]]
  (t2/query-one {:update (t2/table-name :model/Setting)
                 :set    columns
                 :where  [:and [:= :key setting-key]
                          [:or [:= :value_with_aad nil] [:= [:length :value_with_aad] 0]]
                          [:or [:= :value nil] [:= [:length :value] 0]]]}))

(mu/defn upsert-raw-setting!
  "Insert or replace the encoded columns of one setting in a single statement."
  [setting-key :- :string
   value :- :string
   value-with-aad :- :string]
  (t2/query (mdb/upsert-query (t2/table-name :model/Setting) [:key]
                              {:key setting-key :value value :value_with_aad value-with-aad})))

(mu/defn update-raw-setting-row!
  "Set the raw `value` and `value-with-aad` of the Setting row with `setting-key`, returning the number of rows
  updated."
  [setting-key    :- [:or :keyword :string]
   value          :- [:maybe :string]
   value-with-aad :- [:maybe :string]]
  (t2/update! (t2/table-name :model/Setting) {:key (name setting-key)} {:value value, :value_with_aad value-with-aad}))

(mu/defn insert-raw-setting-row!
  "Insert a raw Setting row for `setting-key` holding `value` and `value-with-aad`, returning the number inserted."
  [setting-key    :- [:or :keyword :string]
   value          :- [:maybe :string]
   value-with-aad :- [:maybe :string]]
  (t2/insert! (t2/table-name (t2/resolve-model :model/Setting))
              :key (name setting-key), :value value, :value_with_aad value-with-aad))

(mu/defn current-timestamp-string
  "The application DB's own current timestamp, as a string."
  []
  (mdb/current-timestamp-string (mdb/db-type)))
