(ns dev.settings-catalog-test
  (:require
   [clojure.edn :as edn]
   [clojure.test :refer :all]
   [dev.settings-catalog :as settings-catalog]
   [metabase.settings.core :as setting]))

(set! *warn-on-reflection* true)

(def ^:private base
  {:name               :mail-host
   :type               :string
   :default            nil
   :visibility         :admin
   :encryption         :when-encryption-key-set
   :export?            false
   :sensitive?         true
   :user-local         :never
   :database-local     :never
   :can-read-from-env? true
   :setter             identity
   :feature            nil
   :deprecated-name    nil})

(defn- changes
  "The changes when the setting `base` with `old` becomes `base` with `new`."
  [old new]
  (:changes (first (settings-catalog/breaking-changes
                    (settings-catalog/catalog [(merge base old)])
                    (settings-catalog/catalog [(merge base new)])))))

(deftest ^:parallel entry-changes-test
  (doseq [[expected old new]
          [[nil                         {}                                {}]
           [[:type]                     {}                                {:type :json}]
           [[:default]                  {:default false}                  {:default nil}]
           [[:env-var-removed]          {}                                {:can-read-from-env? false}]
           [[:deprecated-name-removed]  {:deprecated-name :smtp-host}     {}]
           [[:now-read-only]            {}                                {:setter :none}]
           [[:needs-feature]            {}                                {:feature :sso}]
           [nil                         {:feature :sso}                   {}]
           [[:scope]                    {}                                {:user-local :only}]
           [[:more-readers]             {}                                {:visibility :public}]
           [nil                         {:visibility :public}             {:visibility :admin}]
           [[:no-longer-encrypted]      {}                                {:encryption :no}]
           [nil                         {:encryption :no}                 {}]
           [[:no-longer-sensitive]      {}                                {:sensitive? false}]
           [[:now-exported]             {}                                {:export? true}]
           [[:no-longer-exported]       {:export? true}                   {}]
           [[:type :now-exported]       {}                                {:type :json, :export? true}]]]
    (testing [old new]
      (is (= expected (changes old new))))))

(deftest ^:parallel removed-and-renamed-test
  (let [old (settings-catalog/catalog [base])]
    (testing "a setting that is gone"
      (is (=? [{:setting :mail-host, :changes [:removed], :new nil}]
              (settings-catalog/breaking-changes old {}))))
    (testing "a new name that keeps the old one breaks nothing"
      (is (= [] (settings-catalog/breaking-changes
                 old
                 (settings-catalog/catalog [(assoc base :name :smtp-host, :deprecated-name :mail-host)])))))
    (testing "another change made with the rename is still found"
      (is (=? [{:setting :mail-host, :renamed-to :smtp-host, :changes [:type]}]
              (settings-catalog/breaking-changes
               old
               (settings-catalog/catalog [(assoc base :name :smtp-host, :deprecated-name :mail-host, :type :json)])))))
    (testing "a new setting breaks nothing"
      (is (= [] (settings-catalog/breaking-changes {} old))))))

(deftest ^:parallel registered-settings-catalog-test
  (testing "the catalog of the real settings can be written as EDN and read back"
    (let [catalog (settings-catalog/catalog (vals @setting/registered-settings))]
      (is (contains? catalog :site-url))
      (is (= catalog (edn/read-string (pr-str catalog)))))))
