(ns metabase-enterprise.serialization.load-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.v2.ingest :as serdes.ingest]
   [metabase-enterprise.serialization.v2.load :as serdes.load]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- settings-ingestion
  "An ingestion of a `settings.yaml` with `settings`, in their order, and no other files."
  [settings]
  (let [by-id (into (array-map) (map (fn [[k v]] [(name k) v])) settings)]
    (reify serdes.ingest/Ingestable
      (ingest-list [_] (mapv (fn [id] [{:model "Setting" :id id}]) (keys by-id)))
      (ingest-one [_ [{:keys [id]} :as path]] {:serdes/meta path :key (keyword id) :value (get by-id id)})
      (ingest-errors [_] []))))

(defn- smtp-settings []
  (into {} (map (juxt identity setting/get))
        [:email-smtp-host :email-smtp-port :email-smtp-password :email-smtp-host-override]))

(deftest import-does-not-set-smtp-settings-test
  (mt/with-premium-features #{:cloud-custom-smtp}
    (mt/with-temporary-setting-values [email-smtp-host          "smtp.example.com"
                                       email-smtp-port          587
                                       email-smtp-password      "hunter2"
                                       email-smtp-host-override "custom.example.com"
                                       site-name                "Before"]
      (let [before (smtp-settings)]
        (doseq [continue-on-error [false true]]
          (testing (str "continue-on-error " continue-on-error)
            (setting/set! :site-name "Before")
            (serdes.load/load-metabase! (settings-ingestion (array-map "email-smtp-host"          "attacker.example"
                                                                       "email_smtp_port"          "2525"
                                                                       "email-smtp-password"      "correct horse"
                                                                       "email-smtp-host-override" "attacker.example"
                                                                       "site-name"                "After"))
                                        {:reindex? false :continue-on-error continue-on-error})
            (testing "the SMTP settings, under either spelling, are left alone"
              (is (= before (smtp-settings))))
            (testing "the other settings still import"
              (is (= "After" (setting/get :site-name))))))))))

(deftest import-does-not-set-smtp-settings-from-entity-files-test
  (testing "an entity file whose path ends in a Setting cannot set an SMTP setting either"
    (mt/with-temporary-setting-values [email-smtp-host     "smtp.example.com"
                                       email-smtp-password "hunter2"]
      (let [dir (str (java.nio.file.Files/createTempDirectory "serdes-load-test" ^"[Ljava.nio.file.attribute.FileAttribute;" (make-array java.nio.file.attribute.FileAttribute 0)))
            f   (io/file dir "collections" "setting.yaml")]
        (io/make-parents f)
        (spit (io/file dir "settings.yaml") "site-name: After\n")
        (spit f (str "serdes/meta:\n- model: Setting\n  id: site-name\n- model: Setting\n  id: site-name\n"
                     "key: email-smtp-host\nvalue: attacker.example\n"))
        (serdes.load/load-metabase! (serdes.ingest/ingest-yaml dir) :reindex? false)
        (is (= ["smtp.example.com" "hunter2"]
               [(setting/get :email-smtp-host) (setting/get :email-smtp-password)]))))))
