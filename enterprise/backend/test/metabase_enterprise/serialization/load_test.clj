(ns metabase-enterprise.serialization.load-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.v2.ingest :as serdes.ingest]
   [metabase-enterprise.serialization.v2.load :as serdes.load]
   [metabase-enterprise.workspaces.settings]
   [metabase.channel.settings :as channel.settings]
   [metabase.settings.core :as setting :refer [defsetting]]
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

(deftest import-never-sets-protected-settings-test
  ;; a new mail server would get the stored password, and turning workspaces off can delete table remappings
  (testing "an archive can't change the mail server or workspaces"
    (doseq [setting-key (concat [:smtp-override-enabled :workspaces-enabled]
                                (keys channel.settings/smtp-setting-keys)
                                (keys channel.settings/smtp-override-setting-keys))]
      (is (some? (setting/unexportable-reason setting-key))
          (str setting-key " must not be marked :export? true")))))

(deftest import-sets-only-exported-settings-test
  (mt/with-premium-features #{:metabase-ai-managed}
    (mt/with-temporary-setting-values [llm-proxy-base-url         "https://proxy.example"
                                       embedding-app-origins-sdk  "https://app.example"
                                       site-name                  "Before"]
      (let [unexported (fn [] (into {} (map (juxt identity setting/get)) [:llm-proxy-base-url :embedding-app-origins-sdk]))
            before     (unexported)]
        (doseq [continue-on-error [false true]]
          (testing (str "continue-on-error " continue-on-error)
            (setting/set! :site-name "Before")
            (serdes.load/load-metabase! (settings-ingestion (array-map
                                                             ;; :internal: it receives the premium token
                                                             "llm-proxy-base-url"        "https://attacker.example"
                                                             ;; not :internal, but :export? false
                                                             "embedding_app_origins_sdk" "https://attacker.example"
                                                             "site-name"                 "After"))
                                        {:reindex? false :continue-on-error continue-on-error})
            (testing "settings an export never writes are left alone, under either spelling"
              (is (= before (unexported))))
            (testing "the other settings still import"
              (is (= "After" (setting/get :site-name))))))))))

(defn- import-settings!
  "Imports a `settings.yaml` with `settings` and no other files, without reindexing, returning what
  [[serdes.load/load-metabase!]] does."
  [settings & {:as options}]
  (serdes.load/load-metabase! (settings-ingestion settings) (merge {:reindex? false} options)))

(defsetting load-test-database-local-setting
  "An exported setting that is only set per Database, so it has no site-wide value to export."
  :export?        true
  :database-local :only
  :type           :boolean)

(deftest import-skips-settings-without-a-site-wide-value-test
  (testing "a setting that is only set per Database is skipped, and the other settings still import"
    (mt/with-temporary-setting-values [site-name "Before"]
      (is (empty? (:errors (import-settings! (array-map "load-test-database-local-setting" "true"
                                                        "site-name"                        "After")))))
      (is (= "After" (setting/get :site-name))))))

(deftest import-skips-a-setting-under-its-deprecated-name-test
  (testing "an archive can't set an unexported setting through the name it used to have"
    (mt/with-premium-features #{:remote-sync}
      (mt/with-temporary-setting-values [git-sync-url "https://git.example.com/repo.git"]
        (import-settings! {"remote-sync-url" "https://other.example/repo.git"})
        (is (= "https://git.example.com/repo.git" (setting/get :git-sync-url)))))))

(deftest import-logs-why-it-skips-a-setting-test
  (mt/with-log-messages-for-level [messages [metabase-enterprise.serialization.v2.load :warn]]
    (import-settings! {"admin-email" "after@example.com"})
    (is (= ["Skipping Setting admin-email: it is not exported"] (map :message (messages))))))

(deftest import-of-unknown-setting-test
  (testing "an unknown setting fails the import, or with continue-on-error is reported as an error"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown setting" (import-settings! {"no-such-setting" "x"})))
    (is (= ["Failed to load Setting no-such-setting"]
           (map ex-message (:errors (import-settings! {"no-such-setting" "x"} :continue-on-error true)))))))
