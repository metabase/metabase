(ns metabase.serialization.other-specs-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(defn- extract-one [model-name entity]
  (let [[x] (into [] (serialization/export model-name [entity]))]
    (when (instance? Throwable x)
      (throw x))
    x))

(deftest action-round-trip-test
  (testing "a query Action exports its query child, and re-imports it over itself"
    (mt/with-temp [:model/Card        {model-id :id} {:type :model :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))}
                   :model/Action      action         {:type :query :model_id model-id :name "action"}
                   :model/QueryAction _              {:action_id     (:id action)
                                                      :database_id   (mt/id)
                                                      :dataset_query {:database (mt/id)
                                                                      :type     :native
                                                                      :native   {:query "SELECT 1"}}}]
      (let [exported (extract-one :model/Action (t2/select-one :model/Action :id (:id action)))
            db-name  (t2/select-one-fn :name :model/Database :id (mt/id))]
        (is (=? {:type     :query
                 :query    [{:database_id db-name :dataset_query {:database db-name}}]
                 :implicit []}
                exported))
        (t2/delete! :model/QueryAction :action_id (:id action))
        (serialization/load :model/Action [exported])
        (is (=? {:database_id (mt/id)} (t2/select-one :model/QueryAction :action_id (:id action))))))))

(deftest transform-round-trip-test
  (testing "a Transform exports its source query and target with references, and imports them back"
    (mt/with-temp [:model/Transform transform {:name   "transform"
                                               :source {:type  :query
                                                        :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                               :target {:type "table" :schema "PUBLIC" :name "serdes_target"
                                                        :database (mt/id)}}]
      (let [exported (extract-one :model/Transform (t2/select-one :model/Transform :id (:id transform)))
            db-name  (t2/select-one-fn :name :model/Database :id (mt/id))
            [row]    (serialization/import :model/Transform [exported])]
        (is (=? {:source {:query {:database db-name}}
                 :target {:database db-name :name "serdes_target"}}
                exported))
        (is (=? {:source {:query {:database (mt/id)}}
                 :target {:database (mt/id)}}
                row))))))

(deftest import-same-change-of-model-without-update-fn-query-count-test
  (testing "importing one change to many Glossary rows takes as many queries as to few"
    (mt/with-model-cleanup [:model/Glossary]
      (let [import-changed! (fn [n]
                              (let [rows     (t2/insert-returning-instances!
                                              :model/Glossary
                                              (for [i (range n)]
                                                {:term (str "serdes glossary " n " " i) :definition "original"
                                                 :creator_id (mt/user->id :rasta)}))
                                    exported (mapv #(assoc (extract-one :model/Glossary %) :definition "changed") rows)]
                                (u/prog1 (t2/with-call-count [call-count]
                                           (serialization/load :model/Glossary exported)
                                           (call-count))
                                  (is (= #{"changed"}
                                         (t2/select-fn-set :definition :model/Glossary :id [:in (map :id rows)]))))))]
        (import-changed! 1)
        (is (= (import-changed! 4) (import-changed! 12)))))))

(deftest database-is-audit-is-exported-but-not-imported-test
  (mt/with-temp [:model/Database {marked-id :id}   {:engine :postgres :details {} :is_audit true}
                 :model/Database {unmarked-id :id} {:engine :postgres :details {}}]
    (testing "an export keeps is_audit"
      (is (true? (:is_audit (extract-one :model/Database (t2/select-one :model/Database :id marked-id))))))
    (testing "an import with is_audit leaves an existing Database unmarked"
      (let [exported (extract-one :model/Database (t2/select-one :model/Database :id unmarked-id))]
        (serialization/load :model/Database [(assoc exported :is_audit true)])
        (is (false? (t2/select-one-fn :is_audit :model/Database :id unmarked-id)))))
    (testing "an import with is_audit creates a new Database unmarked"
      (mt/with-model-cleanup [:model/Database]
        (let [db-name  "serdes is_audit import"
              exported (-> (extract-one :model/Database (t2/select-one :model/Database :id unmarked-id))
                           (assoc :name db-name :is_audit true :serdes/meta [{:model "Database" :id db-name}]))]
          (serialization/load :model/Database [exported])
          (is (false? (t2/select-one-fn :is_audit :model/Database :name db-name))))))))
