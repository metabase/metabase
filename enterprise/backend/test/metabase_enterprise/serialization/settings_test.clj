(ns metabase-enterprise.serialization.settings-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]))

(deftest serialization-entity-folders-setting-test
  (testing "admins read where serialization finds entity files, the rule a client uses to pick what to upload"
    (is (=? {:folders        (sort serialization/legal-top-level-paths)
             :shared_folders {:data_apps          "data_app.yaml"
                              :custom_viz_plugins "custom_viz_plugin.yaml"}}
            (mt/user-http-request :crowberto :get 200 "setting/serialization-entity-folders"))))
  (testing "it is read-only"
    (is (thrown-with-msg? UnsupportedOperationException #"read-only"
                          (setting/set! :serialization-entity-folders {:folders []})))
    (is (= (sort serialization/legal-top-level-paths) (:folders (setting/get :serialization-entity-folders)))))
  (testing "and for admins only"
    (mt/user-http-request :rasta :get 403 "setting/serialization-entity-folders")))
