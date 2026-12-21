(ns metabase.embedding.settings-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.embedding.settings :as embed.settings]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(deftest show-static-embed-terms-test
  (mt/with-test-user :crowberto
    (testing "when hide-embed-branding? is true (Pro/EE with :embedding feature)"
      (mt/with-premium-features #{:embedding}
        (testing "should always return false regardless of setting value"
          (mt/with-temporary-setting-values [show-static-embed-terms nil]
            (is (not (embed.settings/show-static-embed-terms))))
          (mt/with-temporary-setting-values [show-static-embed-terms true]
            (is (not (embed.settings/show-static-embed-terms))))
          (mt/with-temporary-setting-values [show-static-embed-terms false]
            (is (not (embed.settings/show-static-embed-terms)))))))
    (testing "when hide-embed-branding? is false (OSS/Starter without :embedding feature)"
      (mt/with-premium-features #{}
        (testing "should return the setting value"
          (mt/with-temporary-setting-values [show-static-embed-terms nil]
            (testing "default is true when not set"
              (is (embed.settings/show-static-embed-terms)))
            (testing "returns false after user accepts terms"
              (embed.settings/show-static-embed-terms! false)
              (is (not (embed.settings/show-static-embed-terms))))))))))

(defn- embedding-event?
  "Used to make sure we only test against embedding-events in `snowplow-test/pop-event-data-and-user-id!`."
  [event]
  (-> event :data (get "event") ((fn [s] (boolean (re-matches #".*embedding.*" s))))))

(deftest enable-embedding-test
  (testing "A snowplow event is sent whenever embedding is toggled"
    (mt/with-test-user :crowberto
      (mt/with-premium-features #{:embedding}
        (mt/with-temporary-setting-values [embedding-app-origins-interactive "https://example.com"
                                           enable-embedding-interactive false]
          (let [embedded-dash-count (t2/count :model/Dashboard :enable_embedding true)
                embedded-card-count (t2/count :model/Card :enable_embedding true)
                expected-payload    {"embedding_app_origin_set"   true
                                     "number_embedded_questions"  embedded-card-count
                                     "number_embedded_dashboards" embedded-dash-count}]
            (snowplow-test/with-fake-snowplow-collector
              (embed.settings/enable-embedding-interactive! true)
              (is (= [{:data (merge expected-payload {"event" "interactive_embedding_enabled"})
                       :user-id (str (mt/user->id :crowberto))}]
                     (filter embedding-event? (snowplow-test/pop-event-data-and-user-id!))))
              (mt/with-temporary-setting-values [enable-embedding-interactive false]
                (is (= [{:data
                         (merge expected-payload {"event" "interactive_embedding_disabled"})
                         :user-id (str (mt/user->id :crowberto))}]
                       (filter embedding-event? (snowplow-test/pop-event-data-and-user-id!))))))))))))

(deftest enable-embedding-modular-test
  (testing "Toggling modular embedding sends a simple_event whose event_detail decodes to the context map"
    (mt/with-test-user :crowberto
      (mt/with-premium-features #{:embedding}
        (mt/with-temporary-setting-values [embedding-app-origins-interactive "https://example.com"
                                           enable-embedding-modular false]
          (let [expected-detail {"embedding_app_origin_set"   true
                                 "number_embedded_questions"  (t2/count :model/Card :enable_embedding true)
                                 "number_embedded_dashboards" (t2/count :model/Dashboard :enable_embedding true)}
                ;; `event_detail` arrives as a JSON string, unlike the typed columns `embed_share` used, so decode
                ;; it before comparing -- that round trip is the thing worth asserting.
                pop-events! #(for [event (filter embedding-event? (snowplow-test/pop-event-data-and-user-id!))]
                               (update event :data update "event_detail" json/decode))]
            (snowplow-test/with-fake-snowplow-collector
              (embed.settings/enable-embedding-modular! true)
              (is (= [{:data    {"event"        "modular_embedding_enabled"
                                 "event_detail" expected-detail}
                       :user-id (str (mt/user->id :crowberto))}]
                     (pop-events!)))
              (mt/with-temporary-setting-values [enable-embedding-modular false]
                (is (= [{:data    {"event"        "modular_embedding_disabled"
                                   "event_detail" expected-detail}
                         :user-id (str (mt/user->id :crowberto))}]
                       (pop-events!)))))))))))

(deftest enable-embedding-sidecar-test
  (testing "Toggling side-car embedding sends a simple_event and nothing else"
    (mt/with-test-user :crowberto
      (mt/with-temporary-setting-values [enable-embedding-sidecar false
                                         embedding-secret-key     nil]
        (snowplow-test/with-fake-snowplow-collector
          (embed.settings/enable-embedding-sidecar! true)
          (is (= [{:data    {"event" "sidecar_embedding_enabled"}
                   :user-id (str (mt/user->id :crowberto))}]
                 (filter embedding-event? (snowplow-test/pop-event-data-and-user-id!))))
          (testing "without generating the secret key the other embedding methods sign with"
            (is (nil? (embed.settings/embedding-secret-key))))
          (embed.settings/enable-embedding-sidecar! false)
          (is (= [{:data    {"event" "sidecar_embedding_disabled"}
                   :user-id (str (mt/user->id :crowberto))}]
                 (filter embedding-event? (snowplow-test/pop-event-data-and-user-id!)))))))))

(deftest embedding-secret-key-is-masked-test
  (let [secret (apply str (repeat 64 "a"))]
    (mt/with-temporary-setting-values [embedding-secret-key secret]
      (testing "GET /api/setting returns the masked value"
        (is (= "**********aa"
               (->> (mt/user-http-request :crowberto :get 200 "setting")
                    (some #(when (= "embedding-secret-key" (:key %)) %))
                    :value))))
      (testing "GET /api/session/properties does not include it"
        (is (not (contains? (mt/user-http-request :crowberto :get 200 "session/properties")
                            :embedding-secret-key)))))))

(deftest masked-embedding-secret-key-is-ignored-test
  (let [secret (apply str (repeat 64 "a"))
        mask   "**********aa"]
    (mt/with-temporary-setting-values [embedding-secret-key secret
                                       site-name            "Before"]
      (testing "PUT /api/setting/embedding-secret-key with the masked value keeps the secret"
        (mt/user-http-request :crowberto :put 204 "setting/embedding-secret-key" {:value mask})
        (is (= secret (embed.settings/embedding-secret-key))))
      (testing "PUT /api/setting with the masked value saves the other settings"
        (mt/user-http-request :crowberto :put 204 "setting" {:site-name "After" :embedding-secret-key mask})
        (is (= "After" (t2/select-one-fn :value :model/Setting :key "site-name")))
        (is (= secret (embed.settings/embedding-secret-key)))))))

(defn- legacy-setting
  "Reads a deprecated embedding setting that `enable-embedding-modular` replaces."
  [embedding-method]
  ;; These tests intentionally exercise deprecated settings.
  #_{:clj-kondo/ignore [:deprecated-var]}
  (case embedding-method
    :simple (embed.settings/enable-embedding-simple)
    :static (embed.settings/enable-embedding-static)))

(deftest toggling-embedding-preserves-secret-key-test
  (mt/with-test-user :crowberto
    (mt/with-premium-features #{:embedding :embedding-sdk}
      (snowplow-test/with-fake-snowplow-collector
        (doseq [secret-key [nil "" (apply str (repeat 64 "a"))]]
          (mt/with-temporary-setting-values [enable-embedding             false
                                             enable-embedding-simple      false
                                             enable-embedding-static      false
                                             enable-embedding-modular     false
                                             enable-embedding-sdk         false
                                             enable-embedding-interactive false
                                             embedding-secret-key         secret-key]
            (let [expected-key (embed.settings/embedding-secret-key)]
              (doseq [setting-key [:enable-embedding :enable-embedding-simple :enable-embedding-static
                                   :enable-embedding-modular :enable-embedding-sdk :enable-embedding-interactive]
                      enabled? [true false]]
                (testing (str setting-key " = " enabled? " with secret " (pr-str secret-key))
                  (setting/set! setting-key enabled?)
                  (is (= enabled? (setting/get setting-key)))
                  (is (= expected-key (embed.settings/embedding-secret-key))))))))))))

(def ^:private other-ip "1.2.3.4:5555")

(deftest enable-embedding-SDK-true-ignores-localhosts
  (mt/with-premium-features #{:embedding :embedding-sdk}
    (mt/with-temporary-setting-values [enable-embedding-sdk true]
      (let [origin-value "localhost:*"]
        (embed.settings/embedding-app-origins-sdk! origin-value)
        (testing "All localhosty origins should be ignored, so the result should be empty"
          (embed.settings/embedding-app-origins-sdk! (str origin-value " localhost:8080"))
          (is (= "" (embed.settings/embedding-app-origins-sdk))))
        (testing "Normal ips are added to the list"
          (embed.settings/embedding-app-origins-sdk! (str origin-value " " other-ip))
          (is (= other-ip (embed.settings/embedding-app-origins-sdk))))))))

(deftest enable-embedding-SDK-false-returns-nothing
  (mt/with-premium-features #{:embedding :embedding-sdk}
    (mt/with-temporary-setting-values [enable-embedding-sdk false]
      (embed.settings/embedding-app-origins-sdk! "")
      (let [origin-value (str "localhost:* " other-ip " "
                              (str/join " " (map #(str "localhost:" %) (range 1000 2000))))]
        (embed.settings/embedding-app-origins-sdk! origin-value)
        (is (not (and (embed.settings/enable-embedding-sdk)
                      (embed.settings/embedding-app-origins-sdk))))))))

(defn- depricated-setting-throws [f env & [reason]]
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #".* deprecated.*env vars are set.*"
       (f env)) reason))

(deftest deprecated-enabled-embedding-settings-test
  ;; OK:
  (is (nil? (#'embed.settings/check-enable-settings! {})))
  (is (nil? (#'embed.settings/check-enable-settings! {:mb-enable-embedding-static true})))
  (is (nil? (#'embed.settings/check-enable-settings! {:mb-enable-embedding-static false :mb-enable-embedding-sdk true})))
  (is (nil? (#'embed.settings/check-enable-settings! {:mb-enable-embedding-sdk true})))
  (is (nil? (#'embed.settings/check-enable-settings! {:mb-enable-embedding-interactive true})))
  (is (nil? (#'embed.settings/check-enable-settings! {:mb-enable-embedding-interactive true :mb-enable-embedding-static false})))
  (is (nil? (#'embed.settings/check-enable-settings! {:mb-enable-embedding-interactive false :mb-enable-embedding-sdk true})))
  (is (nil? (#'embed.settings/check-enable-settings! {:mb-enable-embedding-interactive false :mb-enable-embedding-sdk true :mb-enable-embedding-static true})))
  (is (nil? (#'embed.settings/check-enable-settings! {:mb-enable-embedding true})))
  ;; ;; Not OK:
  (depricated-setting-throws #'embed.settings/check-enable-settings! {:mb-enable-embedding true :mb-enable-embedding-static false})
  (depricated-setting-throws #'embed.settings/check-enable-settings! {:mb-enable-embedding true :mb-enable-embedding-sdk false})
  (depricated-setting-throws #'embed.settings/check-enable-settings! {:mb-enable-embedding true :mb-enable-embedding-sdk false :mb-enable-embedding-static true})
  (depricated-setting-throws #'embed.settings/check-enable-settings! {:mb-enable-embedding true :mb-enable-embedding-interactive true :mb-enable-embedding-sdk false})
  (depricated-setting-throws #'embed.settings/check-enable-settings! {:mb-enable-embedding true :mb-enable-embedding-interactive false})
  (depricated-setting-throws #'embed.settings/check-enable-settings! {:mb-enable-embedding true :mb-enable-embedding-interactive false :mb-enable-embedding-static true})
  (depricated-setting-throws #'embed.settings/check-enable-settings! {:mb-enable-embedding true :mb-enable-embedding-interactive false :mb-enable-embedding-sdk true :mb-enable-embedding-static true}))

(deftest deprecated-modular-enabled-embedding-settings-test
  ;; OK:
  (is (nil? (#'embed.settings/check-modular-enable-settings! {})))
  (is (nil? (#'embed.settings/check-modular-enable-settings! {:mb-enable-embedding-modular false})))
  (is (nil? (#'embed.settings/check-modular-enable-settings! {:mb-enable-embedding-static true})))
  (is (nil? (#'embed.settings/check-modular-enable-settings! {:mb-enable-embedding-modular true :mb-enable-embedding-interactive false})))
  (is (nil? (#'embed.settings/check-modular-enable-settings! {:mb-enable-embedding-modular true :mb-enable-embedding-sdk false})))
  ;; Not OK: the modular value would silently override each of these.
  (depricated-setting-throws #'embed.settings/check-modular-enable-settings! {:mb-enable-embedding-modular false :mb-enable-embedding-static true})
  (depricated-setting-throws #'embed.settings/check-modular-enable-settings! {:mb-enable-embedding-modular true :mb-enable-embedding-simple false})
  (depricated-setting-throws #'embed.settings/check-modular-enable-settings! {:mb-enable-embedding-modular false :mb-enable-embedding true}))

(deftest deprecated-origin-embedding-settings-test
  ;; OK:
  (is (nil? (#'embed.settings/check-origins-settings! {})))
  (is (nil? (#'embed.settings/check-origins-settings! {:mb-embedding-app-origin true})))
  (is (nil? (#'embed.settings/check-origins-settings! {:mb-embedding-app-origin false}))
      "shouldn't matter if a setting is true or false, only that it is set (not nil).")
  (is (nil? (#'embed.settings/check-origins-settings! {:mb-embedding-app-origin nil}))
      "shouldn't matter if a setting is true or false, only that it is set (not nil).")
  (is (nil? (#'embed.settings/check-origins-settings! {:mb-embedding-app-origins-sdk true})))
  (is (nil? (#'embed.settings/check-origins-settings! {:mb-embedding-app-origins-interactive true})))
  (is (nil? (#'embed.settings/check-origins-settings! {:mb-embedding-app-origins-interactive false :mb-embedding-app-origins-sdk true})))
  (is (nil? (#'embed.settings/check-origins-settings! {:mb-embedding-app-origin nil :mb-embedding-app-origins-interactive nil :mb-embedding-app-origins-sdk nil})))
  ;; Not OK:
  (depricated-setting-throws #'embed.settings/check-origins-settings! {:mb-embedding-app-origin true :mb-embedding-app-origins-sdk false})
  (depricated-setting-throws #'embed.settings/check-origins-settings! {:mb-embedding-app-origin true :mb-embedding-app-origins-interactive false})
  (depricated-setting-throws #'embed.settings/check-origins-settings! {:mb-embedding-app-origin true :mb-embedding-app-origins-interactive true :mb-embedding-app-origins-sdk false}))

(defn test-enabled-sync! [env expected-behavior]
  ;; reads the deprecated enable-embedding setting on purpose; the sync under test bridges from it
  (let [unsyncd-settings {:enable-embedding             #_{:clj-kondo/ignore [:deprecated-var]} (embed.settings/enable-embedding)
                          :enable-embedding-interactive (embed.settings/enable-embedding-interactive)
                          :enable-embedding-sdk         (embed.settings/enable-embedding-sdk)
                          :enable-embedding-static      (legacy-setting :static)}]
    ;; called for side effects:
    (#'embed.settings/sync-enable-settings! env)
    (cond
      (= expected-behavior :no-op)
      (do (is (= [:no-op (:enable-embedding-interactive unsyncd-settings)] [:no-op (embed.settings/enable-embedding-interactive)]))
          (is (= [:no-op (:enable-embedding-sdk unsyncd-settings)]         [:no-op (embed.settings/enable-embedding-sdk)]))
          (is (= [:no-op (:enable-embedding-static unsyncd-settings)]      [:no-op (legacy-setting :static)])))

      (= expected-behavior :sets-all-true)
      (do (is (= [expected-behavior true] [:sets-all-true (embed.settings/enable-embedding-interactive)]))
          (is (= [expected-behavior true] [:sets-all-true (embed.settings/enable-embedding-sdk)]))
          (is (= [expected-behavior true] [:sets-all-true (legacy-setting :static)])))

      (= expected-behavior :sets-all-false)
      (do (is (= [expected-behavior false] [:sets-all-false (embed.settings/enable-embedding-interactive)]))
          (is (= [expected-behavior false] [:sets-all-false (embed.settings/enable-embedding-sdk)]))
          (is (= [expected-behavior false] [:sets-all-false (legacy-setting :static)])))

      :else (throw (ex-info "Invalid expected-behavior in test-enabled-sync." {:expected-behavior expected-behavior})))))

(deftest sync-enabled-test
  (mt/with-premium-features #{:embedding :embedding-sdk :embedding-simple}
    ;; n.b. illegal combinations will be disallowed by [[embed.settings/check-and-sync-settings-on-startup!]], so we don't test syncing for them.
    (test-enabled-sync! {} :no-op)
    (test-enabled-sync! {:mb-enable-embedding-static true} :no-op)
    (test-enabled-sync! {:mb-enable-embedding-static false} :no-op)
    (test-enabled-sync! {:mb-enable-embedding-interactive true} :no-op)
    (test-enabled-sync! {:mb-enable-embedding-interactive false} :no-op)
    (test-enabled-sync! {:mb-enable-embedding-interactive true :mb-enable-embedding-static true} :no-op)
    (test-enabled-sync! {:mb-enable-embedding-interactive false :mb-enable-embedding-static true} :no-op)
    (test-enabled-sync! {:mb-enable-embedding true} :sets-all-true)
    (test-enabled-sync! {:mb-enable-embedding false} :sets-all-false)))

(defn test-origin-sync! [env expected-behavior]
  (testing (str "origin sync with expected-behavior: " expected-behavior)
    ;; reads the deprecated embedding-app-origin setting on purpose; the sync under test bridges from it
    (let [unsyncd-setting {:embedding-app-origin              #_{:clj-kondo/ignore [:deprecated-var]} (embed.settings/embedding-app-origin)
                           :embedding-app-origins-interactive (embed.settings/embedding-app-origins-interactive)
                           :embedding-app-origins-sdk         (embed.settings/embedding-app-origins-sdk)}]
      ;; called for side effects
      (#'embed.settings/sync-origins-settings! env)
      (cond
        (= expected-behavior :no-op)
        (do (is (= (:embedding-app-origins-interactive unsyncd-setting)
                   (embed.settings/embedding-app-origins-interactive)))
            (is (= (:embedding-app-origins-sdk unsyncd-setting)
                   (embed.settings/embedding-app-origins-sdk))))

        (= expected-behavior :sets-both)
        (do (is (= (:mb-embedding-app-origin env)
                   (embed.settings/embedding-app-origins-interactive)))
            (is (= (:mb-embedding-app-origin env)
                   (embed.settings/embedding-app-origins-sdk))))

        :else (throw (ex-info "Invalid expected-behavior in test-origin-sync." {:expected-behavior expected-behavior}))))))

(deftest sync-origins-test
  ;; n.b. illegal combinations will be disallowed by [[embed.settings/check-and-sync-settings-on-startup!]], so we don't
  ;; test syncing for them.
  (mt/with-premium-features #{:embedding :embedding-sdk :embedding-simple}
    (mt/with-temporary-setting-values [enable-embedding true
                                       enable-embedding-sdk true
                                       enable-embedding-interactive true
                                       enable-embedding-static true
                                       enable-embedding-simple true
                                       embedding-app-origin nil
                                       embedding-app-origins-interactive nil
                                       embedding-app-origins-sdk nil]
      (test-origin-sync! {} :no-op)
      (test-origin-sync! {:mb-embedding-app-origins-sdk other-ip} :no-op)
      (test-origin-sync! {:mb-embedding-app-origins-sdk nil} :no-op)
      (test-origin-sync! {:mb-embedding-app-origins-interactive other-ip} :no-op)
      (test-origin-sync! {:mb-embedding-app-origins-interactive nil} :no-op)
      (test-origin-sync! {:mb-embedding-app-origin other-ip} :sets-both))))

(deftest disable-cors-on-localhost-validation-test
  (testing "Should reject localhost origins when disable-cors-on-localhost is enabled"
    (mt/with-premium-features #{:embedding-sdk}
      (mt/with-temporary-setting-values [enable-embedding-sdk true
                                         disable-cors-on-localhost true
                                         embedding-app-origins-sdk ""]
        (testing "localhost:* should be rejected"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Localhost is not allowed because DISABLE_CORS_ON_LOCALHOST is set."
               (embed.settings/embedding-app-origins-sdk! "localhost:*"))))
        (testing "localhost:3000 should be rejected"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Localhost is not allowed because DISABLE_CORS_ON_LOCALHOST is set."
               (embed.settings/embedding-app-origins-sdk! "localhost:3000"))))
        (testing "localhost mixed with other origins should be rejected"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Localhost is not allowed because DISABLE_CORS_ON_LOCALHOST is set."
               (embed.settings/embedding-app-origins-sdk! "https://example.com localhost:3000")))))))
  (testing "Should allow localhost origins when disable-cors-on-localhost is disabled"
    (mt/with-premium-features #{:embedding-sdk}
      (mt/with-temporary-setting-values [enable-embedding-sdk true
                                         disable-cors-on-localhost false
                                         embedding-app-origins-sdk ""]
        (testing "localhost origins should be allowed"
          (embed.settings/embedding-app-origins-sdk! "localhost:*")
          (is (= "" (embed.settings/embedding-app-origins-sdk)))
          (embed.settings/embedding-app-origins-sdk! "localhost:3000")
          (is (= "" (embed.settings/embedding-app-origins-sdk))))
        (testing "localhost mixed with other origins should work"
          (embed.settings/embedding-app-origins-sdk! "https://example.com localhost:3000")
          (is (= "https://example.com" (embed.settings/embedding-app-origins-sdk))))))))

(deftest toggle-full-app-embedding-test
  (mt/discard-setting-changes [embedding-app-origins-interactive]
    (testing "can't change embedding-app-origins-interactive if :embedding feature is not available"
      (mt/with-premium-features #{}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Setting embedding-app-origins-interactive is not enabled because feature :embedding is not available"
             (embed.settings/embedding-app-origins-interactive! "https://metabase.com")))
        (testing "even if env is set, return the default value"
          (mt/with-temp-env-var-value! [mb-embedding-app-origins-interactive "https://metabase.com"]
            (is (nil? (embed.settings/embedding-app-origins-interactive)))))))))

(deftest toggle-full-app-embedding-test-2
  (mt/discard-setting-changes [embedding-app-origins-interactive]
    (testing "can change embedding-app-origins-interactive if :embedding is enabled"
      (mt/with-premium-features #{:embedding}
        (embed.settings/embedding-app-origins-interactive! "https://metabase.com")
        (is (= "https://metabase.com"
               (embed.settings/embedding-app-origins-interactive)))
        (testing "it works with env too"
          (mt/with-temp-env-var-value! [mb-embedding-app-origins-interactive "ssh://metabase.com"]
            (is (= "ssh://metabase.com"
                   (embed.settings/embedding-app-origins-interactive)))))))))

(deftest enable-embedding-modular-falls-back-to-the-settings-it-replaces-test
  (testing "With nothing set, the merged setting stands for the two it replaces"
    (doseq [legacy-setting [:enable-embedding-simple :enable-embedding-static]]
      (testing (str "on when only " legacy-setting " is on")
        (mt/with-temporary-setting-values [enable-embedding-simple false
                                           enable-embedding-static false]
          (mt/with-temporary-setting-values [enable-embedding-modular nil]
            (setting/set-value-of-type! :boolean legacy-setting true)
            (is (true? (embed.settings/enable-embedding-modular))))))))
  (testing "off when both are off, even with the SDK on, since the SDK has its own setting"
    (mt/with-temporary-setting-values [enable-embedding-simple false
                                       enable-embedding-sdk true
                                       enable-embedding-static false
                                       enable-embedding-modular nil]
      (is (false? (embed.settings/enable-embedding-modular)))))
  (testing "an explicit value wins over the legacy fallback, so turning it off stays off"
    (mt/with-temporary-setting-values [enable-embedding-simple true
                                       enable-embedding-sdk true
                                       enable-embedding-static true
                                       enable-embedding-modular false]
      (is (false? (embed.settings/enable-embedding-modular)))))
  (testing "a legacy setting given by env var counts towards the fallback"
    (mt/with-temporary-setting-values [enable-embedding-simple false
                                       enable-embedding-sdk false
                                       enable-embedding-static false
                                       enable-embedding-modular nil]
      (mt/with-temp-env-var-value! [mb-enable-embedding-static "true"]
        (is (true? (embed.settings/enable-embedding-modular)))))))

(deftest show-modular-embed-terms-falls-back-to-the-settings-it-replaces-test
  (testing "With nothing set, the merged setting stands for the two it replaces"
    (doseq [legacy-setting [:show-simple-embed-terms :show-sdk-embed-terms]]
      (testing (str "shows the legalese when only " legacy-setting " is unaccepted (true)")
        (mt/with-temporary-setting-values [show-simple-embed-terms false
                                           show-sdk-embed-terms false
                                           show-modular-embed-terms nil]
          (setting/set-value-of-type! :boolean legacy-setting true)
          (is (true? (embed.settings/show-modular-embed-terms)))))))
  (testing "does not show the legalese when both have been accepted (false)"
    (mt/with-temporary-setting-values [show-simple-embed-terms false
                                       show-sdk-embed-terms false
                                       show-modular-embed-terms nil]
      (is (false? (embed.settings/show-modular-embed-terms)))))
  (testing "an explicit value wins over the legacy fallback, so accepting (false) keeps the legalese hidden"
    (mt/with-temporary-setting-values [show-simple-embed-terms true
                                       show-sdk-embed-terms true
                                       show-modular-embed-terms false]
      (is (false? (embed.settings/show-modular-embed-terms))))))
