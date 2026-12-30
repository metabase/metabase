(ns metabase.settings.models.setting.grouped-read-test
  "A grouped read gives a configuration that was stored at one moment, whatever is saved while it runs."
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.channel.email :as email]
   [metabase.channel.settings :as channel.settings]
   [metabase.config.core :as config]
   [metabase.premium-features.token-check :as token-check]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.settings.db :as settings.db]
   [metabase.settings.models.setting :as models.setting]
   [metabase.settings.models.setting.cache :as setting.cache]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent.locks ReentrantLock)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defsetting grouped-read-a "a" :type :string :encryption :no)
(defsetting grouped-read-b "b" :type :string :encryption :no)
(defsetting grouped-read-local "local" :type :string :encryption :no :visibility :authenticated :user-local :only)
(defsetting grouped-read-uncached "uncached" :type :string :encryption :no :cache? false)
(defsetting grouped-read-init "init" :type :string :encryption :no :init (constantly "initial"))

(defn- ab [] [(grouped-read-a) (grouped-read-b)])

(defn- grouped-ab [] (setting/with-grouped-read (ab)))

(defmacro ^:private with-ab [& body]
  `(mt/discard-setting-changes [~'grouped-read-a ~'grouped-read-b ~'grouped-read-uncached]
     (setting/set-many! {:grouped-read-a "old" :grouped-read-b "old"})
     ;; The commit made a check due. Do it now, so that no other thread's check reloads the cache during the test.
     (setting.cache/force-restore-cache!)
     ~@body))

(defn- do-while-another-thread-reloads
  "Calls `thunk` on this thread while another one holds the lock that a reload of the cache takes."
  [thunk]
  (let [^ReentrantLock lock (:restore-lock (setting.cache/current-state))
        held                (promise)
        done                (promise)
        holder              (future
                              (.lock lock)
                              (try
                                (deliver held true)
                                (deref done 20000 ::timeout)
                                (finally (.unlock lock))))]
    (is (true? (deref held 10000 ::timeout)))
    (try
      (thunk)
      (finally
        (deliver done true)
        (deref holder 10000 ::timeout)))))

(deftest grouped-read-test
  (with-ab
    (setting/with-grouped-read
      (grouped-read-a)
      (tu/on-other-thread #(setting/set-many! {:grouped-read-a "new" :grouped-read-b "new"}))
      (is (= ["old" "old"] (ab)))
      (is (thrown-with-msg? Exception #"grouped read" (grouped-read-a! "x"))))
    (is (= ["new" "new"] (ab)))
    (t2/with-transaction [_conn]
      (grouped-read-a! "mine")
      (is (= ["mine" "new"] (grouped-ab)) "it sees the transaction's own writes"))))

(deftest grouped-read-before-first-write-test
  (with-ab
    (setting.cache/restore-cache!)
    (t2/update! :model/Setting :key "grouped-read-a" {:value "external"})
    (is (= "old" (get (setting.cache/cache) "grouped-read-a")))
    (t2/with-transaction [_conn]
      (is (= ["external" "old"] (grouped-ab))))))

(deftest grouped-read-with-cache-disabled-test
  (with-ab
    (binding [config/*disable-setting-cache* true]
      (setting/with-grouped-read
        (is (= "old" (grouped-read-a)))
        (is (= "new" (tu/on-other-thread #(grouped-read-b! "new"))))
        (is (= "old" (grouped-read-b))))
      (is (= "new" (grouped-read-b))))))

(deftest grouped-read-with-cache-disabled-reads-the-app-db-test
  (with-ab
    (t2/update! :model/Setting :key "grouped-read-a" {:value "external"})
    (is (= "old" (get (setting.cache/cache) "grouped-read-a")) "premise: the cache is out of date")
    (binding [config/*disable-setting-cache* true]
      (is (= ["external" "old"] (grouped-ab))))))

(deftest nested-grouped-read-test
  (testing "a nested grouped read keeps the values of the outer one"
    (with-ab
      (setting/with-grouped-read
        (is (map? (tu/on-other-thread #(setting/set-many! {:grouped-read-a "new" :grouped-read-b "new"}))))
        (is (= ["old" "old"] (grouped-ab))))
      (is (= ["new" "new"] (grouped-ab))))))

(deftest grouped-read-does-not-initialize-test
  (mt/with-temporary-raw-setting-values [grouped-read-init nil]
    (is (nil? (setting/with-grouped-read (grouped-read-init))))
    (is (not (t2/exists? :model/Setting :key "grouped-read-init")))
    (is (= "initial" (grouped-read-init) (setting/with-grouped-read (grouped-read-init))))))

(deftest grouped-read-refuses-direct-writes-test
  (with-ab
    (is (thrown-with-msg? Exception #"grouped read"
                          (setting/with-grouped-read (setting/set-value-of-type! :string :grouped-read-a "new"))))
    (is (= "old" (grouped-read-a) (settings.db/setting-value "grouped-read-a")))))

(defsetting grouped-read-custom "custom" :type :string :encryption :no
            :setter (fn [_] (throw (ex-info "custom setter ran" {}))))

(deftest grouped-read-refuses-custom-setters-test
  (is (thrown-with-msg? Exception #"grouped read"
                        (setting/with-grouped-read (grouped-read-custom! "new")))))

(deftest grouped-read-after-intervening-commit-test
  (with-ab
    (t2/with-transaction [_conn]
      (grouped-read-a! "first")
      (is (= 1 (tu/on-other-thread #(t2/update! :model/Setting :key "grouped-read-b" {:value "theirs"}))))
      (grouped-read-a! "last")
      ;; Respect the connection's isolation level, including a repeatable-read snapshot.
      (is (= ["last" (settings.db/setting-value "grouped-read-b")] (grouped-ab))))))

(deftest publish-value-and-invalidate-marker-together-test
  (with-ab
    (setting.cache/restore-cache!)
    (let [cache (:cache (setting.cache/current-state))
          seen  (atom [])]
      (is (some? (setting.cache/cached-marker)))
      (add-watch cache ::publication
                 (fn [_ _ old new]
                   (when (and (get old setting.cache/settings-last-updated-key)
                              (not (get new setting.cache/settings-last-updated-key)))
                     ;; A reload could restore the marker at this point.
                     (swap! seen conj (get new "grouped-read-a")))))
      (try
        (grouped-read-a! "new")
        (is (= ["new"] @seen))
        (finally
          (remove-watch cache ::publication))))))

(deftest commits-published-in-another-order-test
  (testing "a grouped read never gets a pair that was never stored, when a commit is published after a later one"
    (with-ab
      (let [publish!    (mt/original-fn #'setting.cache/publish!)
            committed   (promise)
            publish-it  (promise)
            first-write (future
                          (mt/with-dynamic-fn-redefs [setting.cache/publish! (fn [state writes]
                                                                               (deliver committed true)
                                                                               (deref publish-it 20000 ::timeout)
                                                                               (publish! state writes))]
                            (setting/set-many! {:grouped-read-b "first"})))]
        (is (true? (deref committed 10000 ::timeout)))
        (setting/set-many! {:grouped-read-a "second" :grouped-read-b "second"})
        (is (= ["second" "second"] (grouped-ab)))
        (do-while-another-thread-reloads
         (fn []
           (deliver publish-it true)
           (is (map? (deref first-write 10000 ::timeout)))
           (is (= ["second" "first"] (ab)) "control: the cache holds the mix, and separate reads get it")
           (is (= ["second" "second"] (grouped-ab)))))
        (is (= ["second" "second"] (ab) (grouped-ab)))))))

(deftest write-outside-a-transaction-test
  (testing "a write whose reload hasn't run yet doesn't mix with what another instance committed"
    (with-ab
      (let [store-marker! (mt/original-fn #'setting.cache/store-marker!)
            seen          (atom nil)]
        (mt/with-dynamic-fn-redefs [setting.cache/store-marker! (fn []
                                                                  ;; the other instance's commit: rows this cache lacks
                                                                  (t2/update! :model/Setting :key "grouped-read-a" {:value "theirs"})
                                                                  (do-while-another-thread-reloads
                                                                   #(reset! seen {:separate (ab) :grouped (grouped-ab)}))
                                                                  (store-marker!))]
          (grouped-read-b! "ours"))
        (is (= {:separate ["old" "ours"] :grouped ["theirs" "ours"]} @seen))))))

(deftest grouped-read-before-setup-test
  (mt/with-temp-env-var-value! [mb-grouped-read-a "env"]
    (mt/with-dynamic-fn-redefs [mdb/db-is-set-up? (constantly false)
                                settings.db/setting-values-by-key (fn [] (throw (ex-info "DB unavailable" {})))
                                setting.cache/reloaded-values (fn [] (throw (ex-info "cache unavailable" {})))]
      (is (= "env" (setting/with-grouped-read (grouped-read-a)))))))

(deftest grouped-read-user-local-bindings-test
  (let [values {:grouped-read-local "local"}]
    (doseq [binding-value [values (atom values) (delay (atom values))]]
      (setting/with-user-local-values binding-value
        (is (= "local" (setting/with-grouped-read (grouped-read-local))))))))

(deftest grouped-read-inherited-user-values-test
  (let [values (atom {:grouped-read-local "before"})
        resume (promise)]
    (setting/with-user-local-values (delay values)
      (let [reader (setting/with-grouped-read
                     (future (deref resume 5000 nil) (grouped-read-local)))]
        (swap! values assoc :grouped-read-local "after")
        (deliver resume true)
        (is (= "before" (deref reader 5000 ::timeout)))
        (is (= "after" (grouped-read-local)))))))

(deftest direct-write-with-cache-disabled-test
  (with-ab
    (let [store-marker! (mt/original-fn #'setting.cache/store-marker!)
          seen          (atom ::not-called)]
      (mt/with-dynamic-fn-redefs [setting.cache/store-marker! (fn []
                                                                (reset! seen (setting.cache/cached-marker))
                                                                (store-marker!))]
        (binding [config/*disable-setting-cache* true]
          (setting/set-value-of-type! :string :grouped-read-b "ours"))
        (is (nil? @seen))
        (is (= "ours" (grouped-read-b)))))))

(deftest user-local-writes-refused-test
  (let [values (atom {})]
    (setting/with-user-local-values (delay values)
      (is (thrown-with-msg? Exception #"grouped read"
                            (setting/with-grouped-read (grouped-read-local! "new"))))
      (is (empty? @values)))))

(deftest uncached-setting-in-db-snapshot-test
  (with-ab
    (grouped-read-uncached! "old")
    (mt/with-dynamic-fn-redefs [setting.cache/reloaded-values (constantly nil)]
      (setting/with-grouped-read
        (is (= "old" (grouped-read-uncached)))
        (is (= "new" (tu/on-other-thread #(grouped-read-uncached! "new"))))
        (is (= "new" (grouped-read-uncached)))))))

(deftest uncached-setting-test
  (testing "a setting that opts out of the cache is current, also when another instance saved only that setting"
    (with-ab
      (grouped-read-uncached! "old")
      (setting.cache/restore-cache!)
      (let [cache  (:cache (setting.cache/current-state))
            before @cache]
        (grouped-read-uncached! "new")
        ;; what another instance's cache still holds: that save stored no marker, so nothing tells it to reload
        (reset! cache before)
        (is (= "old" (get (setting.cache/cache) "grouped-read-uncached")) "premise: the cache is out of date")
        (is (= ["old" "new"] (setting/with-grouped-read [(grouped-read-a) (grouped-read-uncached)])))))))

(deftest smtp-digest-features-test
  (let [calls (atom 0)]
    (binding [token-check/*token-features* (fn [] (swap! calls inc) #{})]
      (email/smtp-settings-digest))
    (is (= 1 @calls))))

(deftest smtp-batching-test
  (mt/with-temp-env-var-value! [mb-email-max-recipients-per-message nil]
    (mt/with-temporary-setting-values [email-smtp-host "smtp.example.com"
                                       email-max-recipients-per-message 1]
      (let [calls   (atom 0)
            batches (atom [])]
        (binding [token-check/*token-features* (fn [] (swap! calls inc) #{})]
          (mt/with-dynamic-fn-redefs [email/check-email-throttle (fn [_]
                                                                   (is (= 1 @calls))
                                                                   (channel.settings/email-max-recipients-per-message! 2))
                                      email/send-email! (fn [_ message] (swap! batches conj (:to message)))]
            (email/send-message-or-throw! {:subject      "s"
                                           :recipients   ["a@metabase.com" "b@metabase.com"]
                                           :message-type :text
                                           :message      "m"})))
        (is (= 2 (channel.settings/email-max-recipients-per-message)))
        (is (= [["a@metabase.com"] ["b@metabase.com"]] @batches))))))

(defn- do-with-racing-smtp-save!
  "Stores one SMTP configuration, then returns `(thunk)`, during which another thread saves a second one: between the
  read of the host and the read of the username."
  [thunk]
  (mt/with-temp-env-var-value! [mb-email-smtp-host nil mb-email-smtp-username nil]
    (mt/discard-setting-changes [email-smtp-host email-smtp-username]
      (setting/set-many! {:email-smtp-host "old" :email-smtp-username "old"})
      (let [original-get (dynamic-redefs/original-fn #'models.setting/get)
            save!        #(setting/set-many! {:email-smtp-host "new" :email-smtp-username "new"})]
        (u/prog1 (mt/with-dynamic-fn-redefs [models.setting/get (fn [definition-or-name]
                                                                  (when (= :email-smtp-username
                                                                           (:name (setting/resolve-setting definition-or-name)))
                                                                    (tu/on-other-thread save!))
                                                                  (original-get definition-or-name))]
                   (thunk))
          (is (= "new" (channel.settings/email-smtp-host)) "the save landed"))))))

(deftest smtp-test
  (testing "the SMTP settings that are used, when a save lands between two of their reads"
    (let [used (fn [thunk]
                 (let [used (atom nil)]
                   (mt/with-dynamic-fn-redefs [email/send-email!  (fn [settings _email] (reset! used settings))
                                               email/smtp-connect (fn [settings & _] (reset! used settings))]
                     (do-with-racing-smtp-save! thunk))
                   (select-keys @used [:host :user])))]
      (is (= {:host "old" :user "new"}
             (do-with-racing-smtp-save! (fn []
                                          {:host (channel.settings/email-smtp-host)
                                           :user (channel.settings/email-smtp-username)})))
          "control: separate reads mix two configurations")
      (testing "to send an email"
        (is (= {:host "old" :user "old"}
               (used #(email/send-message-or-throw! {:subject      "s"
                                                     :recipients   ["a@metabase.com"]
                                                     :message-type :text
                                                     :message      "m"})))))
      (testing "to check the connection"
        (is (= {:host "old" :user "old"} (used email/check-smtp-connection)))))))

(deftest smtp-digest-uses-one-configuration-test
  (let [digest-of (fn [host username]
                    (mt/with-temporary-setting-values [email-smtp-host host email-smtp-username username]
                      (email/smtp-settings-digest)))]
    (mt/with-temp-env-var-value! [mb-email-smtp-host nil mb-email-smtp-username nil]
      (is (not= (digest-of "old" "old") (digest-of "old" "new"))
          "control: mixing two configurations changes the digest")
      (is (= (digest-of "old" "old") (do-with-racing-smtp-save! email/smtp-settings-digest))))))
