(ns metabase.serialization.entity-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]))

(deftest restore-identity-test
  (testing "identity columns that only a full `serdes/meta` path holds come from that path"
    (are [model path expected]
         (= expected (serialization/key-of
                      (serialization/restore-identity
                       {:serdes/meta (conj (mapv (fn [[m id]] {:model m :id id}) path) {:model model :id "1"})})))
      "FieldUserSettings" [["Database" "db"] ["Schema" "PUBLIC"] ["Table" "t"] ["Field" "f"]]
      [:model/FieldUserSettings ["db" "PUBLIC" "t" "f"]]

      "TableUserSettings" [["Database" "db"] ["Table" "t"]]
      [:model/TableUserSettings ["db" nil "t"]]

      "OsiAiContext"      [["Database" "db"] ["Schema" "PUBLIC"] ["Table" "t"]]
      [:model/OsiAiContext ["table" ["db" "PUBLIC" "t"]]]

      "OsiAiContext"      [["Card" "Card1AAAAAAAAAAAAAAAA"]]
      [:model/OsiAiContext ["card" "Card1AAAAAAAAAAAAAAAA"]]))
  (testing "identity columns a file has stay as they are"
    (let [entity {:serdes/meta [{:model "Database" :id "db"} {:model "Table" :id "t"} {:model "TableUserSettings" :id "1"}]
                  :table_id    ["other" nil "t"]}]
      (is (= entity (serialization/restore-identity entity)))))
  (testing "file whose `serdes/meta` names only its model is unchanged"
    (let [entity {:serdes/meta [{:model "FieldValues"}] :type "full"}]
      (is (= entity (serialization/restore-identity entity))))))

(deftest without-defaults-test
  (testing "keys that are nil or at their default are left out, in children too, and missing children are an empty list"
    (is (= {:serdes/meta [{:model "Dashboard"}]
            :name        "Test dashboard"
            :tabs        []
            :dashcards   [{:row 0 :series []}]}
           (serialization.entity/without-defaults
            :model/Dashboard
            {:serdes/meta        [{:model "Dashboard"}]
             :name               "Test dashboard"
             :description        nil
             :archived           false
             :auto_apply_filters true
             :dashcards          [{:row 0 :col nil}]}))))
  (testing "the keys only an import reads are kept"
    (let [database {:serdes/meta [{:model "Database"}] :name "Test database" :engine "h2" :details {:db "mem:test"}}]
      (is (= database (serialization.entity/without-defaults :model/Database database))))))
