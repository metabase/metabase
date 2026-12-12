(ns metabase.serialization.entity-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.spec :as serialization.spec]))

(set! *warn-on-reflection* true)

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

(deftest schema-version-test
  (.addMethod ^clojure.lang.MultiFn serialization.spec/spec :model/VersionedThing
              (constantly {:schema          [:map [:name :string] [:size {:optional true} :int]
                                             [:color {:optional true} :string]]
                           :schema-version  2
                           :version-schemas {0 [:map {:closed true} [:serdes/meta any?] [:name :string]]
                                             1 [:map {:closed true} [:serdes/meta any?] [:name :string]
                                                [:size {:optional true} :int]]}}))
  (try
    (testing "an exported entity gets the lowest version whose schema reads it, and no version for 0"
      (are [entity expected] (= expected (serialization.entity/meta-of :model/VersionedThing
                                                                       (assoc entity :serdes/meta
                                                                              [{:model "VersionedThing"}])))
        {:name "a"}                       [{:model "VersionedThing"}]
        {:name "a" :size 1}               [{:model "VersionedThing" :schema_version 1}]
        {:name "a" :size 1 :color "red"}  [{:model "VersionedThing" :schema_version 2}]))
    (testing "the meta of a model whose spec declares a schema version holds it, and a file keeps it"
      (is (= [{:model "VersionedThing" :schema_version 2}] (serialization.entity/meta-of :model/VersionedThing)))
      (is (= [{:model "VersionedThing" :schema_version 2}]
             (-> {:serdes/meta (serialization.entity/meta-of :model/VersionedThing)}
                 serialization/storable
                 :serdes/meta))))
    (testing "the meta of a model whose spec declares none names only the model"
      (is (= [{:model "Dashboard"}] (serialization.entity/meta-of :model/Dashboard))))
    (testing "an entity is too new only when its schema version is greater than its model's"
      (are [model-meta too-new?] (= too-new? (serialization/too-new? {:serdes/meta [model-meta]}))
        {:model "VersionedThing"}                     false
        {:model "VersionedThing" :schema_version 1}   false
        {:model "VersionedThing" :schema_version 2}   false
        {:model "VersionedThing" :schema_version 3}   true
        {:model "Dashboard" :schema_version 1}        true
        {:model "Unknown"}                            false
        {:model "Unknown" :schema_version 1}          true))
    (testing "a schema version that is not a positive integer throws, naming the model and the value"
      (are [version] (thrown-with-msg? clojure.lang.ExceptionInfo
                                       #"The schema_version of Dashboard is .*, not a positive integer"
                                       (serialization/too-new?
                                        {:serdes/meta [{:model "Dashboard" :schema_version version}]}))
        "2" 0 -1 1.5 true))
    (finally
      (remove-method serialization.spec/spec :model/VersionedThing))))
