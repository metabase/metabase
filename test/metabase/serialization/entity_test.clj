(ns metabase.serialization.entity-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.extract :as serialization.extract]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.malli.registry :as mr]))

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

(defn- do-with-versioned-bird
  "Calls `thunk` while the model `:model/VersionedBird` has a spec at schema version 2, whose version 0 reads a bird
  with a name, and version 1 one with a name and a wingspan."
  [thunk]
  (.addMethod ^clojure.lang.MultiFn serialization.spec/spec :model/VersionedBird
              (constantly {:schema          [:map
                                             [:name :string]
                                             [:wingspan {:optional true}
                                              [:int {:decode/normalize #(cond-> % (string? %) parse-long)}]]
                                             [:color {:optional true} :string]]
                           :schema-version  2
                           :version-schemas {0 [:map {:closed true} [:serdes/meta any?] [:name :string]]
                                             1 [:map {:closed true} [:serdes/meta any?] [:name :string]
                                                [:wingspan {:optional true} :int]]}}))
  (try
    (thunk)
    (finally
      (remove-method serialization.spec/spec :model/VersionedBird))))

(deftest exported-entity-gets-lowest-version-that-reads-it-test
  (do-with-versioned-bird
   (fn []
     (testing "an exported entity gets the lowest version whose schema reads it, and no version for 0"
       (are [entity expected] (= expected (serialization.entity/meta-of :model/VersionedBird
                                                                        (assoc entity :serdes/meta
                                                                               [{:model "VersionedBird"}])))
         {:name "Sparrow"}                                [{:model "VersionedBird"}]
         {:name "Sparrow" :wingspan 21}                   [{:model "VersionedBird" :schema_version 1}]
         {:name "Sparrow" :wingspan 21 :color "brown"}    [{:model "VersionedBird" :schema_version 2}]))
     (testing "the version schemas match the entity as the spec's schema normalizes it"
       (is (= [{:model "VersionedBird" :schema_version 1}]
              (serialization.entity/meta-of :model/VersionedBird
                                            {:name "Sparrow" :wingspan "21" :serdes/meta [{:model "VersionedBird"}]})))))))

(deftest meta-of-model-holds-its-schema-version-test
  (do-with-versioned-bird
   (fn []
     (testing "the meta of a model whose spec declares a schema version holds it, and a file keeps it"
       (is (= [{:model "VersionedBird" :schema_version 2}] (serialization.entity/meta-of :model/VersionedBird)))
       (is (= [{:model "VersionedBird" :schema_version 2}]
              (-> {:serdes/meta (serialization.entity/meta-of :model/VersionedBird)}
                  serialization/storable
                  :serdes/meta))))
     (testing "the schema of a serialized entity's meta accepts its schema version"
       (is (mr/validate :metabase.models.schema/external-meta (serialization.entity/meta-of :model/VersionedBird)))))))

(deftest ^:parallel meta-of-unversioned-model-names-only-model-test
  (testing "the meta of a model whose spec declares no schema version names only the model"
    (is (= [{:model "Dashboard"}] (serialization.entity/meta-of :model/Dashboard)))))

(deftest too-new-compares-entity-version-with-model-version-test
  (do-with-versioned-bird
   (fn []
     (testing "an entity is too new only when its schema version is greater than its model's"
       (are [model-meta too-new?] (= too-new? (serialization/too-new? {:serdes/meta [model-meta]}))
         {:model "VersionedBird"}                                 false
         {:model "VersionedBird" :schema_version 1}               false
         {:model "VersionedBird" :schema_version 2}               false
         {:model "VersionedBird" :schema_version 3}               true
         {:model "VersionedBird" :schema_version (biginteger 3)}  true
         {:model "VersionedBird" :schema_version 99999999999999999999N} true
         {:model "Dashboard" :schema_version 1}                   true
         {:model "Unknown"}                                       false
         {:model "Unknown" :schema_version 1}                     true)))))

(deftest ^:parallel too-new-throws-for-invalid-schema-version-test
  (testing "a schema version that is not a positive integer throws, naming the model and the value"
    (are [version] (thrown-with-msg? clojure.lang.ExceptionInfo
                                     #"The schema_version of Dashboard is .*, not a positive integer"
                                     (serialization/too-new?
                                      {:serdes/meta [{:model "Dashboard" :schema_version version}]}))
      "2" 0 -1 1.5 true nil)))

(deftest ^:parallel too-new-message-escapes-path-and-model-test
  (testing "the skip message quotes the path and the model, so that neither starts a new log line"
    (is (= "Skipping \"birds/robin\\n.yaml\": it is \"Robin\\nERROR\" schema version 1, and this Metabase reads up to 0"
           (serialization/too-new-message "birds/robin\n.yaml"
                                          {:serdes/meta [{:model "Robin\nERROR" :schema_version 1}]})))))

(deftest export-writes-lowest-version-whose-closed-meta-schema-reads-entity-test
  (letfn [(export [meta-0 meta-1]
            (.addMethod ^clojure.lang.MultiFn serialization.spec/spec :model/VersionedBird
                        (constantly {:schema          [:map [:name :string] [:size {:optional true} :int]]
                                     :copy            [:name :size]
                                     :schema-version  2
                                     :version-schemas {0 [:map {:closed true} [:serdes/meta meta-0] [:name :string]]
                                                       1 [:map {:closed true} [:serdes/meta meta-1] [:name :string]
                                                          [:size {:optional true} :int]]}}))
            (try
              (mapv :serdes/meta (serialization.extract/extract-batch :model/VersionedBird nil
                                                                      [{:name "a"} {:name "a" :size 1}]))
              (finally
                (remove-method serialization.spec/spec :model/VersionedBird))))]
    (testing "version schemas that accept any `serdes/meta`"
      (is (= [[{:model "VersionedBird"}] [{:model "VersionedBird" :schema_version 1}]]
             (export any? any?))))
    (testing "version schemas whose `serdes/meta` is closed, as the older versions store it"
      (is (= [[{:model "VersionedBird"}] [{:model "VersionedBird" :schema_version 1}]]
             (export [:tuple [:map {:closed true} [:model :string]]]
                     [:tuple [:map {:closed true} [:model :string] [:schema_version {:optional true} [:= 1]]]]))))))
