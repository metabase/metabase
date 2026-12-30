(ns metabase.cmd.rotate-encryption-key-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.encryption :as mdb.encryption]
   [metabase.app-db.setting :as mdb.setting]
   [metabase.cmd.copy :as copy]
   [metabase.cmd.core :as cmd]
   [metabase.cmd.dump-to-h2-test :as dump-to-h2-test]
   [metabase.cmd.load-from-h2 :as load-from-h2]
   [metabase.cmd.rotate-encryption-key :refer [rotate-encryption-key!]]
   [metabase.cmd.test-util :as cmd.test-util]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.models.interface :as mi]
   [metabase.settings.core :refer [defsetting]]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.initialize.db :as initialize.db]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.encryption-test :as encryption-test]
   [metabase.util.i18n :as i18n]
   [toucan2.core :as t2])
  (:import
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defsetting rotate-test-plaintext-setting
  "Test setting -- a setting that is not encrypted at rest."
  :visibility :internal
  :encryption :no)

(defsetting rotate-test-encrypted-setting
  "Test setting -- a setting that is encrypted at rest."
  :visibility :internal
  :encryption :when-encryption-key-set)

(defn- raw-value [keyy]
  (:value (t2/query-one {:select [:value]
                         :from   [(t2/table-name :model/Setting)]
                         :where  [:= :key keyy]})))

(deftest cmd-rotate-encryption-key-errors-when-failed-test
  (mt/with-dynamic-fn-redefs [rotate-encryption-key! #(throw (Exception. "err"))
                              cmd/system-exit!       identity]
    (is (= 1 (cmd/rotate-encryption-key
              "89ulvIGoiYw6mNELuOoEZphQafnF/zYe+3vT+v70D1A=")))))

(deftest rotate-encryption-key!-test
  (encryption-test/with-secret-key nil
    (let [h2-fixture-db-file @cmd.test-util/fixture-db-file-path
          db-name            (str "test_" (u/lower-case-en (mt/random-name)))
          original-timestamp "2021-02-11 18:38:56.042236+00"
          [k1 k2 k3]         ["89ulvIGoiYw6mNELuOoEZphQafnF/zYe+3vT+v70D1A="
                              "yHa/6VEQuIItMyd5CNcgV9nXvzZcX6bWmiY0oOh6pLU="
                              "BCQbKNVu6N8TQ2BwyTC0U0oCBqsvFVr2uhEM/tRgJUM="]
          user-id            (atom nil)
          secret-val         "surprise!"
          secret-id-enc      (atom nil)
          secret-id-unenc    (atom nil)]
      (mt/test-drivers #{:postgres :h2 :mysql}
        (let [data-source (dump-to-h2-test/persistent-data-source driver/*driver* db-name)]
          ;; `database.details` use mi/transform-encrypted-json as transformation
          ;; the original definition of mi/transform-encrypted-json has a cached version of out transform
          ;; in this test we change they key multiple times and we don't want the value to be cached when key change
          (mt/with-dynamic-fn-redefs [mi/transform-encrypted-json (fn [source]
                                                                    {:in  mi/encrypted-json-in
                                                                     :out (mi/decrypt-error-context source mi/encrypted-json-out)})]
            (binding [;; EXPLANATION FOR WHY THIS TEST WAS FLAKY
                      ;; at this point, all the state switching craziness that happens for
                      ;; `metabase.util.i18n.impl/site-locale-from-setting` has already taken place, so this function has
                      ;; been bootstrapped to now return the site locale from the real, actual setting function
                      ;; the trouble is, when we are swapping out the app DB, attempting to fetch the setting value WILL
                      ;; FAIL, since there is no `SETTING `table yet created
                      ;; the `load-from-h2!`, by way of invoking `copy!`, below, needs the site locale to internationalize
                      ;; its loading progress messages (ex: "Set up h2 source database and run migrations...")
                      ;; the reason this test has been flaky is that if we get "lucky" the *cached* value of the site
                      ;; locale setting is returned, instead of the setting code having to query the app DB for it, and
                      ;; hence no error occurs, but for a cache miss, then the error happens
                      ;; this dynamic rebinding will bypass the call to `i18n/site-locale` and hence avoid that whole mess
                      i18n/*site-locale-override*    "en"

                      ;; while we're at it, disable the setting cache entirely; we are effectively creating a new app DB
                      ;; so the cache itself is invalid and can only mask the real issues
                      config/*disable-setting-cache* true]
              (mdb/with-application-db (mdb.connection/application-db driver/*driver* data-source)
                (when-not (= driver/*driver* :h2)
                  (tx/create-db! driver/*driver* {:database-name db-name}))
                (initialize.db/load-snapshot-if-empty!)
                (binding [copy/*copy-h2-database-details* true]
                  (load-from-h2/load-from-h2! h2-fixture-db-file))
                (t2/insert! :model/Setting {:key "rotate-test-plaintext-setting", :value "unencrypted value"})
                (t2/insert! (t2/table-name :model/Setting) {:key            "settings-last-updated"
                                                            :value          original-timestamp
                                                            :value_with_aad (encryption/maybe-encrypt
                                                                             original-timestamp
                                                                             {:aad (mdb.setting/setting-aad "settings-last-updated")})})
                (let [u (first (t2/insert-returning-instances! :model/User {:email        "nobody@nowhere.com"
                                                                            :first_name   "No"
                                                                            :last_name    "Body"
                                                                            :password     "nopassword"
                                                                            :is_active    true
                                                                            :is_superuser false}))]
                  (reset! user-id (u/the-id u)))
                (let [secret (first (t2/insert-returning-instances! :model/Secret {:name       "My Secret (plaintext)"
                                                                                   :kind       "password"
                                                                                   :value      (.getBytes secret-val StandardCharsets/UTF_8)
                                                                                   :creator_id @user-id}))]
                  (reset! secret-id-unenc (u/the-id secret)))
                (encryption-test/with-secret-key k1
                  (t2/insert! :model/Setting {:key "rotate-test-encrypted-setting", :value "encrypted with k1"})
                  (mdb.encryption/encrypt-db driver/*driver* data-source nil)
                  (t2/update! :model/Database :id 1 {:details {:db "/tmp/test.db"}})
                  ;; other encrypted-json columns that must also be re-encrypted on rotation
                  (t2/update! :model/Database :id 1 {:settings {:database-enable-actions true}})
                  (t2/update! :model/User :id @user-id {:settings {:locale "en"}})
                  (let [secret (first (t2/insert-returning-instances! :model/Secret {:name       "My Secret (encrypted)"
                                                                                     :kind       "password"
                                                                                     :value      (.getBytes secret-val StandardCharsets/UTF_8)
                                                                                     :creator_id @user-id}))]
                    (reset! secret-id-enc (u/the-id secret))))
                (testing "rotating with the same key is a noop"
                  (encryption-test/with-secret-key k1
                    (rotate-encryption-key! k1)
                    ;; plain->newkey
                    (testing "for unencrypted values"
                      (is (not= "unencrypted value" (raw-value "rotate-test-plaintext-setting")))
                      (is (= "unencrypted value" (t2/select-one-fn :value :model/Setting :key "rotate-test-plaintext-setting")))
                      (is (mt/secret-value-equals? secret-val (t2/select-one-fn :value :model/Secret :id @secret-id-unenc))))
                    ;; samekey->samekey
                    (testing "for values encrypted with the same key"
                      (is (not= "encrypted with k1" (raw-value "rotate-test-encrypted-setting")))
                      (is (= "encrypted with k1" (t2/select-one-fn :value :model/Setting :key "rotate-test-encrypted-setting")))
                      (is (mt/secret-value-equals? secret-val (t2/select-one-fn :value :model/Secret :id @secret-id-enc))))))
                (testing "settings-last-updated is updated AND plaintext"
                  (is (not= original-timestamp (raw-value "settings-last-updated")))
                  (is (not (encryption/possibly-encrypted-string? (raw-value "settings-last-updated")))))
                (testing "rotating with a new key is recoverable"
                  (encryption-test/with-secret-key k1 (rotate-encryption-key! k2))
                  (testing "with new key"
                    (encryption-test/with-secret-key k2
                      (is (= "unencrypted value" (t2/select-one-fn :value :model/Setting :key "rotate-test-plaintext-setting")))
                      (is (= {:db "/tmp/test.db"} (t2/select-one-fn :details :model/Database :id 1)))
                      (is (= {:database-enable-actions true} (t2/select-one-fn :settings :model/Database :id 1)))
                      (is (= {:locale "en"} (t2/select-one-fn :settings :model/User :id @user-id)))
                      (is (mt/secret-value-equals? secret-val (t2/select-one-fn :value :model/Secret :id @secret-id-unenc)))))
                  (testing "but not with old key"
                    (encryption-test/with-secret-key k1
                      ;; reading a value that looks encrypted but can't be decrypted with the current key throws rather
                      ;; than returning the raw ciphertext, so it can never be mistaken for a real plaintext value
                      (is (thrown? clojure.lang.ExceptionInfo (t2/select-one-fn :value :model/Setting :key "rotate-test-plaintext-setting")))
                      (is (thrown? clojure.lang.ExceptionInfo (t2/select-one-fn :details :model/Database :id 1)))
                      (is (thrown? clojure.lang.ExceptionInfo (t2/select-one-fn :settings :model/Database :id 1)))
                      (is (thrown? clojure.lang.ExceptionInfo (t2/select-one-fn :settings :model/User :id @user-id)))
                      (is (thrown? clojure.lang.ExceptionInfo
                                   (t2/select-one-fn :value :model/Secret :id @secret-id-unenc))))))
                (testing "full rollback when a database details looks encrypted with a different key than the current one"
                  (encryption-test/with-secret-key k3
                    (let [db (first (t2/insert-returning-instances! :model/Database {:name "k3", :engine :mysql, :details {:db "/tmp/k3.db"}}))]
                      (is (=? {:name "k3"}
                              db))))
                  (encryption-test/with-secret-key k2
                    (let [db (first (t2/insert-returning-instances! :model/Database {:name "k2", :engine :mysql, :details {:db "/tmp/k2.db"}}))]
                      (is (=? {:name "k2"}
                              db)))
                    (is (thrown-with-msg?
                         clojure.lang.ExceptionInfo
                         #"Can't decrypt app db with MB_ENCRYPTION_SECRET_KEY"
                         (rotate-encryption-key! k3))))
                  (encryption-test/with-secret-key k3
                    (is (thrown? clojure.lang.ExceptionInfo (t2/select-one-fn :details :model/Database :name "k2")))
                    (is (= {:db "/tmp/k3.db"} (t2/select-one-fn :details :model/Database :name "k3")))))
                (testing "rotate-encryption-key! to nil decrypts the encrypted keys"
                  (t2/update! :model/Database :id 1 {:details {:db "/tmp/test.db"}})
                  (t2/update! :model/Database {:name "k3"} {:details {:db "/tmp/test.db"}})
                  (encryption-test/with-secret-key k2 ; with the last key that we rotated to in the test
                    (rotate-encryption-key! nil))
                  (is (= "unencrypted value" (raw-value "rotate-test-plaintext-setting")))
                  ;; at this point, both the originally encrypted, and the originally unencrypted secret instances
                  ;; should be decrypted
                  (is (mt/secret-value-equals? secret-val (t2/select-one-fn :value :model/Secret :id @secret-id-unenc)))
                  (is (mt/secret-value-equals? secret-val (t2/select-one-fn :value :model/Secret :id @secret-id-enc))))
                (testing "short keys fail to rotate"
                  (is (thrown? Throwable (rotate-encryption-key! "short"))))))))))))

(defn- set-encryption-check-raw!
  "Set the raw value of the `encryption-check` sentinel setting, replacing any existing row."
  [value]
  (t2/delete! (t2/table-name :model/Setting) :key "encryption-check")
  (t2/insert! (t2/table-name :model/Setting) {:key "encryption-check" :value value}))

(defn- insert-user-with-raw-settings!
  "Insert a row directly into the `core_user` table (bypassing model transforms) and return its id."
  [raw-settings]
  (first (t2/insert-returning-pks! (t2/table-name :model/User) {:email         (str (mt/random-name) "@nowhere.test")
                                                                :first_name    "No"
                                                                :last_name     "Body"
                                                                :password      "nopassword"
                                                                :password_salt "nosalt"
                                                                :date_joined   [:now]
                                                                :is_superuser  false
                                                                :is_active     true
                                                                ;; NOT NULL, and the model hook that fills it is bypassed
                                                                :entity_id     (u/generate-nano-id)
                                                                :settings      raw-settings})))

(defn- insert-channel-with-raw-details!
  "Insert a row directly into the `channel` table (bypassing model transforms) and return its id."
  [raw-details]
  (first (t2/insert-returning-pks! (t2/table-name :model/Channel) {:name       (mt/random-name)
                                                                   :type       "channel/http"
                                                                   :details    raw-details
                                                                   :active     true
                                                                   :created_at [:now]
                                                                   :updated_at [:now]})))

(deftest decrypt-db-undecryptable-values-test
  (let [k1        "89ulvIGoiYw6mNELuOoEZphQafnF/zYe+3vT+v70D1A="
        k2        "yHa/6VEQuIItMyd5CNcgV9nXvzZcX6bWmiY0oOh6pLU="
        k2-hashed (encryption/validate-and-hash-secret-key k2)]
    (testing "when encryption-check verifies the key, a clearable column under an unknown key is reset to {} instead of aborting"
      (mt/with-empty-h2-app-db!
        (encryption-test/with-secret-key k1
          (set-encryption-check-raw! (encryption/encrypt (str (random-uuid))))
          (let [good-id (insert-user-with-raw-settings! (encryption/encrypt "{\"locale\":\"en\"}"))
                bad-id  (insert-user-with-raw-settings! (encryption/encrypt "{\"locale\":\"fr\"}" {:secret-key k2-hashed}))]
            (mdb/decrypt-db :h2 (mdb/data-source))
            (is (= "{\"locale\":\"en\"}" (t2/select-one-fn :settings (t2/table-name :model/User) :id good-id)))
            (is (= "{}" (t2/select-one-fn :settings (t2/table-name :model/User) :id bad-id)))
            (is (= "unencrypted" (t2/select-one-fn :value (t2/table-name :model/Setting) :key "encryption-check")))))))
    (testing "when encryption-check does not decrypt, decryption aborts before touching any rows"
      (mt/with-empty-h2-app-db!
        (let [user-id (encryption-test/with-secret-key k1
                        (set-encryption-check-raw! (encryption/encrypt (str (random-uuid))))
                        (insert-user-with-raw-settings! (encryption/encrypt "{\"locale\":\"en\"}")))
              raw-settings (t2/select-one-fn :settings (t2/table-name :model/User) :id user-id)]
          (encryption-test/with-secret-key k2
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"Database was encrypted with a different key than the MB_ENCRYPTION_SECRET_KEY environment contains"
                 (mdb/decrypt-db :h2 (mdb/data-source)))))
          (is (= raw-settings (t2/select-one-fn :settings (t2/table-name :model/User) :id user-id))))))
    (testing "without an encryption-check sentinel, an undecryptable value still aborts even in a clearable column"
      (mt/with-empty-h2-app-db!
        (encryption-test/with-secret-key k1
          (t2/delete! (t2/table-name :model/Setting) :key "encryption-check")
          (insert-user-with-raw-settings! (encryption/encrypt "{\"locale\":\"fr\"}" {:secret-key k2-hashed}))
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Can't decrypt app db with MB_ENCRYPTION_SECRET_KEY"
               (mdb/decrypt-db :h2 (mdb/data-source)))))))
    (testing "an undecryptable value in a non-clearable column aborts even when the key is verified"
      (mt/with-empty-h2-app-db!
        (encryption-test/with-secret-key k1
          (set-encryption-check-raw! (encryption/encrypt (str (random-uuid))))
          (insert-channel-with-raw-details! (encryption/encrypt "{\"url\":\"http://bad\"}" {:secret-key k2-hashed}))
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Can't decrypt app db with MB_ENCRYPTION_SECRET_KEY"
               (mdb/decrypt-db :h2 (mdb/data-source)))))))))
