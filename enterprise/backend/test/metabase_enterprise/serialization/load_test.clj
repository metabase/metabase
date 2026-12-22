(ns metabase-enterprise.serialization.load-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.v2.ingest :as serdes.ingest]
   [metabase-enterprise.serialization.v2.load :as serdes.load]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]))

(defn- settings-ingestion
  "An ingestion of a `settings.yaml` with `settings`, in their order, and no other files."
  [settings]
  (let [by-id (into (array-map) (map (fn [[k v]] [(name k) v])) settings)]
    (reify serdes.ingest/Ingestable
      (ingest-list [_] (mapv (fn [id] [:model/Setting id]) (keys by-id)))
      (ingest-many [_ ks] (mapv (fn [[_ id]] {:serdes/meta [{:model "Setting"}] :key id :value (get by-id id)}) ks))
      (ingest-errors [_] [])
      (ingest-path [_ _] nil))))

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
