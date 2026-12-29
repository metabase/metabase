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
   [metabase.settings.models.setting.cache :as setting.cache]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent.locks ReentrantLock)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defsetting grouped-read-a "a" :type :string :encryption :no)
(defsetting grouped-read-b "b" :type :string :encryption :no)
(defsetting grouped-read-local "local" :type :string :encryption :no :visibility :authenticated :user-local :only)
(defsetting grouped-read-uncached "uncached" :type :string :encryption :no :cache? false)

(defn- ab [] [(grouped-read-a) (grouped-read-b)])

(defn- grouped-ab [] (setting/with-grouped-read (ab)))

(defn- on-other-thread
  "Calls `thunk` on a thread that inherits no bindings, so it is outside this thread's transaction."
  [thunk]
  (let [result (promise)]
    (.start (Thread. #(deliver result (try (thunk) (catch Throwable e e)))))
    (deref result 10000 ::timeout)))

(defmacro ^:private with-ab [& body]
  `(mt/discard-setting-changes [~'grouped-read-a ~'grouped-read-b ~'grouped-read-uncached]
     (setting/set-many! {:grouped-read-a "old" :grouped-read-b "old"})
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
      (on-other-thread #(setting/set-many! {:grouped-read-a "new" :grouped-read-b "new"}))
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
        (is (= "new" (on-other-thread #(grouped-read-b! "new"))))
        (is (= "old" (grouped-read-b))))
      (is (= "new" (grouped-read-b))))))

(defsetting grouped-read-custom "custom" :type :string :encryption :no
            :setter (fn [_] (throw (ex-info "custom setter ran" {}))))

(deftest grouped-read-refuses-custom-setters-test
  (is (thrown-with-msg? Exception #"grouped read"
                        (setting/with-grouped-read (grouped-read-custom! "new")))))

(deftest grouped-read-after-intervening-commit-test
  (with-ab
    (t2/with-transaction [_conn]
      (grouped-read-a! "first")
      (is (= 1 (on-other-thread #(t2/update! :model/Setting :key "grouped-read-b" {:value "theirs"}))))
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
        (is (= "new" (on-other-thread #(grouped-read-uncached! "new"))))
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

(deftest smtp-test
  (testing "the SMTP settings a send uses, when a save lands between two of its reads"
    (mt/with-temp-env-var-value! [mb-email-smtp-host nil mb-email-smtp-username nil]
      (mt/discard-setting-changes [email-smtp-host email-smtp-username]
        (let [username (dynamic-redefs/original-fn #'channel.settings/email-smtp-username)
              sent     (atom nil)
              racing   (fn [send!]
                         (setting/set-many! {:email-smtp-host "old" :email-smtp-username "old"})
                         (mt/with-dynamic-fn-redefs
                           [email/send-email! (fn [smtp-settings _email] (reset! sent smtp-settings))
                            channel.settings/email-smtp-username
                            (fn []
                              (on-other-thread #(setting/set-many! {:email-smtp-host "new" :email-smtp-username "new"}))
                              (username))]
                           (select-keys (or (send!) @sent) [:host :user])))]
          (is (= {:host "old" :user "new"} (racing #'email/smtp-settings))
              "control: separate reads mix two configurations")
          (is (= {:host "old" :user "old"}
                 (racing #(email/send-message-or-throw! {:subject      "s"
                                                         :recipients   ["a@metabase.com"]
                                                         :message-type :text
                                                         :message      "m"}))))
          (is (= "new" (channel.settings/email-smtp-host)) "the save landed"))))))
