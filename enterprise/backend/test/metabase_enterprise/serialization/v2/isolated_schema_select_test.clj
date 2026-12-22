(ns metabase-enterprise.serialization.v2.isolated-schema-select-test
  "An export that names no Tables takes none of the rows that belong to a Table of a workspace isolation schema, which
  the app DB sandbox hides from every reader but sync."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.v2.select :as select]
   [metabase.app-db.core :as mdb]
   [metabase.test :as mt]))

(deftest export-without-targets-leaves-out-isolated-rows-test
  (mt/with-temp [:model/Database {db :id} {}
                 :model/Table    {t :id}  {:db_id db :schema "public" :name "orders"}
                 :model/Field    {f :id}  {:table_id t :name "total"}]
    (mdb/with-warehouse-tables
      (mt/with-temp [:model/Table             {h :id}      {:db_id db :schema "mb__isolation_x" :name "orders"}
                     :model/Field             {hf :id}     {:table_id h :name "total"}
                     :model/FieldValues       {hfv :id}    {:field_id hf :values ["secret"]}
                     :model/FieldUserSettings {hfus :id}   {:field_id hf :description "hidden"}
                     :model/Dimension         {hdim :id}   {:field_id hf :type :internal :name "hidden"}
                     :model/TableUserSettings {htus :id}   {:table_id h :description "hidden"}
                     :model/FieldValues       {fv :id}     {:field_id f :values ["visible"]}
                     :model/FieldUserSettings {fus :id}    {:field_id f :description "visible"}
                     :model/TableUserSettings {tus :id}    {:table_id t :description "visible"}]
        (mdb/with-default-worktree-scope
          (doseq [[model visible hidden] [[:model/Field f hf]
                                          [:model/FieldValues fv hfv]
                                          [:model/FieldUserSettings fus hfus]
                                          [:model/Dimension nil hdim]
                                          [:model/TableUserSettings tus htus]]]
            (testing model
              (let [ids (set (select/select-ids model {}))]
                (when visible
                  (is (contains? ids visible) "control: the visible row is exported"))
                (is (not (contains? ids hidden)))))))))))
