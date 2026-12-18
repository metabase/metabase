(ns metabase-enterprise.serialization.settings-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]))

(deftest serialization-entity-files-setting-test
  (testing "admins read the glob patterns of the files serialization reads, which a client uploads"
    (let [patterns (mt/user-http-request :crowberto :get 200 "setting/serialization-entity-files")]
      (testing "one for each top-level folder, any YAML file in it"
        (is (= (count serialization/legal-top-level-paths) (count patterns)))
        (is (every? (set patterns) ["collections/**/*.yaml" "databases/**/*.yaml"])))
      (testing "and only the entity file in a folder that also holds a data app's or a plugin's source"
        (is (every? (set patterns) ["data_apps/**/data_app.yaml" "custom_viz_plugins/**/custom_viz_plugin.yaml"]))
        (is (not-any? (set patterns) ["data_apps/**/*.yaml" "custom_viz_plugins/**/*.yaml"])))))
  (testing "it is read-only"
    (is (thrown-with-msg? UnsupportedOperationException #"read-only"
                          (setting/set! :serialization-entity-files [])))
    (is (= (count serialization/legal-top-level-paths) (count (setting/get :serialization-entity-files)))))
  (testing "and for admins only"
    (mt/user-http-request :rasta :get 403 "setting/serialization-entity-files")))
