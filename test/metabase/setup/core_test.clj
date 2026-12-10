(ns metabase.setup.core-test
  (:require
   [buddy.core.codecs :as codecs]
   [clojure.test :refer :all]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.encryption :as mdb.encryption]
   [metabase.app-db.setting :as mdb.setting]
   [metabase.appearance.core :as appearance]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.models.interface :as mi]
   [metabase.query-processor.middleware.cache-backend.interface :as i]
   [metabase.settings.models.setting :as setting]
   [metabase.settings.models.setting.cache :as setting.cache]
   [metabase.setup.core :as setup]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.initialize.db :as initialize.db]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.encryption-test :as encryption-test]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :test-users))

(deftest has-user-setup-ignores-internal-user-test
  (mt/with-empty-h2-app-db!
    (is (t2/exists? :model/User :id config/internal-mb-user-id)
        "Sense check the internal user exists")
    (testing "`has-user-setup` should return false for an empty instance with only an internal user"
      (is (false? (setup/has-user-setup))))
    (testing "`has-user-setup` should return true as soon as a user is created"
      (mt/with-temp [:model/User _ {}]
        (is (true? (setup/has-user-setup)))))))

(deftest has-user-setup-cached-test
  (testing "The has-user-setup getter should cache truthy results since it can never become falsey"
    ;; make sure some test users are created.
    (mt/initialize-if-needed! :test-users)
    (setting.cache/restore-cache!)
    (let [counted (fn [n]
                    (t2/with-call-count [call-count]
                      (dotimes [_ n]
                        (is (true? (setup/has-user-setup))))
                      (call-count)))]
      (counted 1)
      (is (= (counted 2) (counted 6)))))
  (testing "Return falsey for an empty instance. Values should be cached for current app DB to support swapping in tests/REPL"
    (mt/with-sample-h2-app-db!
      (let [counted (fn [n]
                      (t2/with-call-count [call-count]
                        (dotimes [_ n]
                          (is (false? (setup/has-user-setup))))
                        (call-count)))]
        (counted 1)
        (testing "Should continue doing new DB calls as long as there is no User"
          (is (< (counted 2) (counted 6)))))))
  (testing "Switch back to the 'normal' app DB; value should still be cached for it"
    (setting.cache/restore-cache!)
    (t2/with-call-count [call-count]
      (is (true?
           (setup/has-user-setup)))
      (is (zero? (call-count))))))

(deftest clear-token-test
  (testing "clear-token! removes the setup token so an unusable value isn't left in (public) Settings (UXW-4359)"
    (mt/with-empty-h2-app-db!
      (let [token (setup/create-token!)]
        (testing "a token exists and validates before it is cleared"
          (is (string? token))
          (is (= token (setup/setup-token)))
          (is (true? (setup/token-match? token))))
        (testing "after clearing, the token is gone and no longer validates"
          (setup/clear-token!)
          (is (nil? (setup/setup-token)))
          (is (false? (setup/token-match? token))))
        (testing "create-token! mints a fresh token after clearing"
          (let [new-token (setup/create-token!)]
            (is (string? new-token))
            (is (not= token new-token))
            (is (= new-token (setup/setup-token)))))))))

(deftest has-example-dashboard-id-setting-test
  (mt/with-sample-h2-app-db!
    (testing "The example-dashboard-id setting should be set if the example content is loaded"
      (is (= 1
             (appearance/example-dashboard-id)))))
  (testing "The example-dashboard-id setting should be nil if the example content isn't loaded"
    (mt/with-empty-h2-app-db!
      (is (nil? (appearance/example-dashboard-id)))))
  (testing "The example-dashboard-id setting should be reset to nil if the example dashboard is archived"
    (mt/with-sample-h2-app-db!
      (is (= 1
             (appearance/example-dashboard-id)))
      (t2/update! :model/Dashboard :id 1 {:archived true})
      (is (nil? (appearance/example-dashboard-id))))))

(deftest sample-content-permissions-test
  (mt/with-sample-h2-app-db!
    (let [dashboard  (t2/select-one :model/Dashboard :creator_id config/internal-mb-user-id)
          collection (t2/select-one :model/Collection :id (:collection_id dashboard))
          card       (t2/select-one :model/Card :creator_id config/internal-mb-user-id)]
      (testing "Rasta (as a member of 'All Users') should have sufficient privileges to edit the example content"
        (mt/with-current-user (mt/user->id :rasta)
          (is (true? (mi/can-write? (t2/hydrate dashboard :can_write))))
          (is (true? (mi/can-write? (t2/hydrate card :can_write))))
          (is (true? (mi/can-write? (t2/hydrate collection :can_write)))))))
    (let [sample-db       (t2/select-one :model/Database :is_sample true)
          sample-db-table (t2/select-one :model/Table :db_id (:id sample-db))
          sample-db-field (t2/select-one :model/Field :table_id (:id sample-db-table))]
      (testing "Rasta (as a member of 'All Users') should have read but not write privileges to the sample database"
        (mt/with-current-user (mt/user->id :rasta)
          (is (true? (mi/can-read? (t2/hydrate sample-db :can_read))))
          (is (true? (mi/can-read? (t2/hydrate sample-db-table :can_read))))
          (is (true? (mi/can-read? (t2/hydrate sample-db-field :can_read))))
          (is (false? (mi/can-write? (t2/hydrate sample-db :can_write))))
          (is (false? (mi/can-write? (t2/hydrate sample-db-table :can_write))))
          (is (false? (mi/can-write? (t2/hydrate sample-db-field :can_write))))))
      (testing "Crowberto (as an admin member of 'All Users') should have write privileges to the sample database"
        (mt/with-current-user (mt/user->id :crowberto)
          (is (true? (mi/can-write? (t2/hydrate sample-db :can_write))))
          (is (true? (mi/can-write? (t2/hydrate sample-db-table :can_write))))
          (is (true? (mi/can-write? (t2/hydrate sample-db-field :can_write)))))))))

(deftest encryption-test
  (mt/test-drivers #{:h2 :mysql :postgres}
    (testing "Database can start with no encryption"
      (encryption-test/with-secret-key nil
        (mt/with-temp-empty-app-db [_conn driver/*driver*]
          (initialize.db/load-snapshot-if-empty!)
          (mdb/setup-db! :create-sample-content? false)
          (t2/insert! :model/Database {:engine "h2", :name "test-db", :details {:db "/tmp/test.db"}})
          (let [cache-backend (i/cache-backend :db)]
            (i/save-results! cache-backend (codecs/to-bytes "cache-key") (codecs/to-bytes "cache-value"))
            (is (nil? (t2/select-one-fn :value "setting" :key "encryption-check")))
            (is (not (encryption/possibly-encrypted-string? (t2/select-one-fn :details "metabase_database"))))
            (is (= 1 (t2/count :model/QueryCache)))
            (testing "Adding a key to an existing instance refuses to start rather than encrypting on its own"
              (encryption-test/with-secret-key "key1"
                (reset! (:status (mdb.connection/current-application-db)) ::setup-finished)
                (is (thrown-with-msg? Exception #"already contains data.*run `enable-encryption`"
                                      (mdb/setup-db! :create-sample-content? false)))
                (is (nil? (t2/select-one-fn :value "setting" :key "encryption-check")))
                (is (not (encryption/possibly-encrypted-string? (t2/select-one-fn :details "metabase_database"))))
                (is (= 1 (t2/count :model/QueryCache)))
                (testing "after `enable-encryption` the database is encrypted and starts"
                  (mdb/encrypt-db driver/*driver* (mdb/data-source) nil)
                  (is (encryption/decryptable-string? (:value (t2/select-one "setting" :key "encryption-check"))))
                  (is (encryption/decryptable-string? (:details (t2/select-one "metabase_database"))))
                  (testing "Cache is cleared on encryption"
                    (is (= 0 (t2/count :model/QueryCache))))
                  (reset! (:status (mdb.connection/current-application-db)) ::setup-finished)
                  (is (= :done (mdb/setup-db! :create-sample-content? false))))))))))
    (testing "Database created with encryption configured is encrypted"
      (mt/with-temp-empty-app-db [_conn driver/*driver*]
        (encryption-test/with-secret-key "key2"
          (mdb/setup-db! :create-sample-content? true)
          (mdb/encrypt-plaintext-columns!)
          (is (encryption/decryptable-string? (t2/select-one-fn :value "setting" :key "encryption-check")))
          (is (encryption/decryptable-string? (t2/select-one-fn :details "metabase_database")))
          (testing "Re-running server works"
            (reset! (:status (mdb.connection/current-application-db)) ::setup-finished)
            (mdb/setup-db! :create-sample-content? false)
            (is (encryption/decryptable-string? (:value (t2/select-one "setting" :key "encryption-check")))))
          (testing "A missing sentinel on a database whose content decrypts with the key is written back on startup"
            (t2/delete! (t2/table-name :model/Setting) :key "encryption-check")
            (reset! (:status (mdb.connection/current-application-db)) ::setup-finished)
            (is (= :done (mdb/setup-db! :create-sample-content? false)))
            (is (u/uuid-string? (encryption/maybe-decrypt (t2/select-one-fn :value "setting" :key "encryption-check")))))
          (testing "The legacy plaintext \"unencrypted\" marker on such a database is replaced the same way"
            (t2/delete! (t2/table-name :model/Setting) :key "encryption-check")
            (t2/insert! (t2/table-name :model/Setting) {:key "encryption-check", :value "unencrypted"})
            (reset! (:status (mdb.connection/current-application-db)) ::setup-finished)
            (is (= :done (mdb/setup-db! :create-sample-content? false)))
            (is (u/uuid-string? (encryption/maybe-decrypt (t2/select-one-fn :value "setting" :key "encryption-check")))))
          (testing "Starting without the key throws"
            (encryption-test/with-secret-key nil
              (reset! (:status (mdb.connection/current-application-db)) ::setup-finished)
              (is (thrown-with-msg? Exception #"MB_ENCRYPTION_SECRET_KEY environment variable was NOT set"
                                    (mdb/setup-db! :create-sample-content? false)))))
          (testing "Different encryption key throws an error"
            (encryption-test/with-secret-key "different-key"
              (reset! (:status (mdb.connection/current-application-db)) ::setup-finished)
              (is (thrown-with-msg? Exception #"Database was encrypted with a different key than the MB_ENCRYPTION_SECRET_KEY environment contains" (mdb/setup-db! :create-sample-content? false)))
              (let [setting-value (:value (t2/select-one "setting" :key "site-uuid-for-version-info-fetching"))] ; need to select directly from "settings" to avoid auto-decryption
                (is (not (u/uuid-string? setting-value)))))))))))

(defn- set-encryption-check-raw! [value]
  (t2/delete! (t2/table-name :model/Setting) :key "encryption-check")
  (when value
    (t2/insert! (t2/table-name :model/Setting) {:key "encryption-check", :value value})))

(deftest sentinel-state-never-triggers-encryption-test
  (testing "a restart must never encrypt a pre-existing plaintext row, whatever state the sentinel is in"
    (mt/with-sample-h2-app-db!
      (encryption-test/with-secret-key "sentinel-state-key-1"
        (mdb/encrypt-db :h2 (mdb/data-source) nil)
        (let [db-id      (t2/select-one-fn :id (t2/table-name :model/Database))
              plaintext  "{\"host\":\"example.com\"}"
              raw-detail #(t2/select-one-fn :details (t2/table-name :model/Database) :id db-id)
              restart!   (fn []
                           (reset! (:status (mdb.connection/current-application-db)) ::setup-finished)
                           (mdb/setup-db! :create-sample-content? false))]
          (is (encryption/decryptable-string? (raw-detail)))
          (t2/update! (t2/table-name :model/Database) {:id db-id} {:details plaintext})
          (testing "with the sentinel deleted"
            (set-encryption-check-raw! nil)
            (is (thrown-with-msg? Exception #"not marked as encrypted and already contains data" (restart!)))
            (testing "the plaintext row is untouched and still rejected by the strict read"
              (is (= plaintext (raw-detail)))
              (is (thrown? Exception (:details (t2/select-one :model/Database :id db-id)))))
            (testing "no sentinel was written"
              (is (nil? (t2/select-one-fn :value (t2/table-name :model/Setting) :key "encryption-check")))))
          (testing "\na plaintext random-uuid sentinel is rejected as a wrong key"
            (set-encryption-check-raw! (str (random-uuid)))
            (is (thrown-with-msg? Exception #"encrypted with a different key" (restart!)))
            (is (= plaintext (raw-detail))))
          (testing "\nthe legacy \"unencrypted\" marker reads as no sentinel: the plaintext row still refuses startup"
            (set-encryption-check-raw! "unencrypted")
            (is (thrown-with-msg? Exception #"not marked as encrypted and already contains data" (restart!)))
            (is (= plaintext (raw-detail)))
            (testing "and no sentinel was written"
              (is (= "unencrypted" (t2/select-one-fn :value (t2/table-name :model/Setting) :key "encryption-check"))))))))))

(deftest fresh-install-with-encryption-key-test
  (testing "a database created with MB_ENCRYPTION_SECRET_KEY set stores every encrypted-at-rest value encrypted"
    (mt/with-temp-empty-app-db [_conn :h2]
      (encryption-test/with-secret-key "fresh-install-test-key-1234"
        (testing "and sets up without a warning: nothing on a fresh install is legacy data"
          (is (= [] (mt/with-log-messages-for-level [messages [metabase.app-db :warn]]
                      (mdb/setup-db! :create-sample-content? true)
                      (messages)))))
        (testing "the sample content's example-dashboard-id setting is stored whole and encrypted"
          (let [{:keys [value value_with_aad]} (t2/select-one (t2/table-name :model/Setting) :key "example-dashboard-id")]
            (is (= "1" (encryption/maybe-decrypt value)))
            (is (= "1" (encryption/maybe-decrypt value_with_aad {:aad (mdb.setting/setting-aad "example-dashboard-id")})))))
        (testing "encrypted-at-rest columns (read raw, so no model transform can hide a plaintext value)"
          (doseq [[table column] @#'mdb.encryption/encrypted-string-columns
                  {:keys [id value]} (t2/select [table :id [column :value]] {:where [:!= column nil]})]
            (testing (format "%s.%s id %s" (name table) (name column) id)
              (is (encryption/decryptable-string? value)))))
        (testing "encrypted-at-rest bytes columns"
          (doseq [[table column] @#'mdb.encryption/encrypted-bytes-columns
                  {:keys [id value]} (t2/select [table :id [column :value]] {:where [:!= column nil]})]
            (testing (format "%s.%s id %s" (name table) (name column) id)
              (is (encryption/decryptable-bytes? (#'mdb.encryption/maybe-blob->bytes value))))))
        (testing "settings that are encrypted at rest"
          (doseq [{k :key v :value} (t2/select (t2/table-name :model/Setting) {:where [:!= :value nil]})
                  :let [definition (get @setting/registered-settings (keyword k))]
                  :when (and definition (not= :no (:encryption definition)))]
            (testing k
              (is (encryption/decryptable-string? v)))))
        (testing "every setting's value_with_aad, under its own setting's AAD"
          (doseq [{k :key v :value_with_aad} (t2/select (t2/table-name :model/Setting) {:where [:!= :value_with_aad nil]})]
            (testing k
              (is (encryption/decryptable-string? v {:aad (mdb.setting/setting-aad k)})))))
        (testing "and the startup sweep then has nothing left to encrypt"
          (is (= [] (mt/with-log-messages-for-level [messages [metabase.app-db :warn]]
                      (mdb/encrypt-plaintext-columns!)
                      (messages)))))))))
