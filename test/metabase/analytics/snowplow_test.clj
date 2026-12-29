(ns metabase.analytics.snowplow-test
  (:require
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [metabase.analytics.core :as analytics]
   [metabase.analytics.settings :as analytics.settings]
   [metabase.analytics.snowplow :as snowplow]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.models.setting.cache :as setting.cache]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.version.core :as version]
   [toucan2.core :as t2])
  (:import
   (com.github.erosb.jsonsKema FormatValidationPolicy JsonParser SchemaLoader Validator ValidatorConfig)
   (com.snowplowanalytics.snowplow.tracker.events SelfDescribing)
   (com.snowplowanalytics.snowplow.tracker.http ApacheHttpClientAdapter)
   (com.snowplowanalytics.snowplow.tracker.payload SelfDescribingJson)
   (java.net InetAddress ServerSocket)
   (java.util LinkedHashMap)
   (org.apache.http.client.config CookieSpecs RequestConfig)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(def ^:dynamic *snowplow-collector*
  "Fake Snowplow collector"
  (atom []))

(defn- normalize-map
  "Normalizes and returns the data in a LinkedHashMap extracted from a Snowplow object"
  [^LinkedHashMap m]
  (->> m (into {}) walk/keywordize-keys))

(defn- fake-track-event-impl!
  "A function that can be used in place of track-event-impl! which pulls and decodes the payload, context and subject ID
  from an event and adds it to the in-memory [[*snowplow-collector*]] queue."
  [collector _tracker ^SelfDescribing event]
  (let [payload                            (-> event .getPayload .getMap normalize-map)
        ;; Don't normalize keys in [[properties]] so that we can assert that they are snake-case strings in the test
        ;; cases
        properties                         (-> (or (:ue_pr payload)
                                                   (u/decode-base64 (:ue_px payload)))
                                               json/decode)
        subject                            (when-let [subject (.getSubject event)]
                                             (-> subject .getSubject normalize-map))
        [^SelfDescribingJson context-json] (.getContext event)
        context                            (normalize-map (.getMap context-json))]
    (swap! collector conj {:properties properties, :subject subject, :context context})))

(defn do-with-fake-snowplow-collector!
  "Impl for `with-fake-snowplow-collector` macro; prefer using that rather than calling this directly."
  [f]
  ;; Its first read sends an event of its own, which must not reach the collector.
  (analytics/instance-creation)
  (mt/with-temporary-setting-values [snowplow-available    true
                                     anon-tracking-enabled true]
    (binding [*snowplow-collector* (atom [])]
      (let [collector *snowplow-collector*] ;; get a reference to the atom
        (mt/with-dynamic-fn-redefs [snowplow/track-event-impl! (partial fake-track-event-impl! collector)]
          (f))))))

;;; TODO -- rename to `with-fake-snowplow-collector!` because this is not thread-safe
(defmacro with-fake-snowplow-collector
  "Creates a new fake snowplow collector in a dynamic scope, and redefines the track-event! function so that analytics
  events are parsed and added to the fake collector.

  Fetch the contents of the collector by calling [[snowplow-collector-contents]]."
  [& body]
  {:style/indent 0}
  `(do-with-fake-snowplow-collector! (fn [] ~@body)))

(defn- clear-snowplow-collector!
  []
  (reset! *snowplow-collector* []))

(defn pop-event-data-and-user-id!
  "Returns a vector containing the event data from each tracked event in the Snowplow collector as well as the user ID
  of the profile associated with each event, and clears the collector."
  []
  (let [events @*snowplow-collector*]
    (clear-snowplow-collector!)
    (map (fn [events] {:data    (-> events :properties (get "data") (get "data"))
                       :user-id (-> events :subject :uid)})
         events)))

(defn valid-datetime-for-snowplow?
  "Check if a datetime string has the format that snowplow accepts.
  The string should have the format yyyy-mm-dd'T'HH:mm:ss.SSXXX which is a RFC3339 format.
  Reference: https://json-schema.org/understanding-json-schema/reference/string.html#dates-and-times"
  [t]
  (try
    (java.time.LocalDate/parse
     t
     (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.SSXXX"))
    true
    (catch Exception _e
      false)))

(deftest custom-content-test
  (testing "Snowplow events include a custom context that includes the schema, instance ID, version, token features
           and creation timestamp"
    (with-fake-snowplow-collector
      (analytics/track-event! :snowplow/account {:event :new-instance-created})
      (is (= {:schema "iglu:com.metabase/instance/jsonschema/1-1-2",
              :data {:id                           (analytics.settings/analytics-uuid)
                     :version                      {:tag (:tag (version/version))}
                     :token_features               (premium-features/token-features)
                     :created_at                   (analytics/instance-creation)
                     :application_database         (#'snowplow/app-db-type)
                     :application_database_version (#'snowplow/app-db-version)}}
             (:context (first @*snowplow-collector*))))
      (testing "the created_at should have the format be formatted as RFC3339"
        (is (valid-datetime-for-snowplow?
             (get-in (first @*snowplow-collector*) [:context :data :created_at])))))))

(deftest ip-address-override-test
  (testing "IP address on Snowplow subject is overridden with a dummy value (127.0.0.1)"
    (with-fake-snowplow-collector
      (mt/with-test-user :rasta
        (analytics/track-event! :snowplow/dashboard {:dashboard-id 1})
        (is (partial= {:uid (str (mt/user->id :rasta)) :ip "127.0.0.1"}
                      (:subject (first @*snowplow-collector*))))))))

(deftest track-event-test
  (with-fake-snowplow-collector
    (mt/with-test-user :rasta
      (testing "Data sent into [[analytics/track-event!]] for each event type is propagated to the Snowplow collector,
               with keys converted into snake-case strings, and the subject's user ID being converted to a string."
        ;; Trigger instance-creation event by calling the `instance-creation` setting function for the first time
        (t2/delete! :model/Setting :key "instance-creation")
        (setting.cache/restore-cache!)
        (analytics/instance-creation)
        (is (= [{:data    {"event" "new_instance_created"}
                 :user-id nil}]
               (pop-event-data-and-user-id!)))
        (let [user-id-str (str (mt/user->id :rasta))]
          (analytics/track-event! :snowplow/account {:event :new-user-created} 1)
          (is (= [{:data    {"event" "new_user_created"}
                   :user-id "1"}]
                 (pop-event-data-and-user-id!)))
          (analytics/track-event! :snowplow/invite
                                  {:event           :invite-sent
                                   :invited-user-id 2
                                   :source          "admin"})
          (is (= [{:data    {"invited_user_id" 2, "event" "invite_sent", "source" "admin"}
                   :user-id user-id-str}]
                 (pop-event-data-and-user-id!)))
          (analytics/track-event! :snowplow/dashboard
                                  {:event        :dashboard-created
                                   :dashboard-id 1})
          (is (= [{:data    {"dashboard_id" 1, "event" "dashboard_created"}
                   :user-id user-id-str}]
                 (pop-event-data-and-user-id!)))
          (analytics/track-event! :snowplow/dashboard
                                  {:event        :question-added-to-dashboard
                                   :dashboard-id 1
                                   :question-id  2})
          (is (= [{:data    {"dashboard_id" 1, "event" "question_added_to_dashboard", "question_id" 2}
                   :user-id user-id-str}]
                 (pop-event-data-and-user-id!)))
          (analytics/track-event! :snowplow/database
                                  {:event        :database-connection-successful
                                   :database     :postgres
                                   :database-id  1
                                   :source       :admin
                                   :dbms_version "14.1"})
          (is (= [{:data    {"database" "postgres"
                             "database_id" 1
                             "event" "database_connection_successful"
                             "dbms_version" "14.1"
                             "source" "admin"}
                   :user-id user-id-str}]
                 (pop-event-data-and-user-id!)))
          (analytics/track-event! :snowplow/database
                                  {:event    :database-connection-failed
                                   :database :postgres
                                   :source   :admin})
          (is (= [{:data    {"database" "postgres", "event" "database_connection_failed", "source" "admin"}
                   :user-id user-id-str}]
                 (pop-event-data-and-user-id!)))
          (analytics/track-event! :snowplow/timeline
                                  {:event       :new-event-created
                                   :source      "question"
                                   :question_id 1})
          (is (= [{:data    {"event" "new_event_created", "source" "question", "question_id" 1}
                   :user-id user-id-str}]
                 (pop-event-data-and-user-id!)))
          (testing "Snowplow events are not sent when tracking is disabled"
            (mt/with-temporary-setting-values [anon-tracking-enabled false]
              (analytics/track-event! :snowplow/account {:event :new_instance_created} nil)
              (is (= [] (pop-event-data-and-user-id!))))))))))

(defn- ai-service-event-schema-violation
  "The failure of `event-data` against the Iglu schema that an ai_service_event is sent with, or nil when it is valid."
  [event-data]
  (let [path   (str "snowplow/iglu-client-embedded/schemas/com.metabase/ai_service_event/jsonschema/"
                    (#'snowplow/schema->version :snowplow/ai_service_event))
        ;; Otherwise the loader would fetch the meta-schema that `$schema` names over the network
        schema (-> (json/decode (slurp path)) (dissoc "$schema") json/encode)]
    (.validate (Validator/create (.load (SchemaLoader. schema))
                                 (ValidatorConfig. FormatValidationPolicy/ALWAYS))
               (.parse (JsonParser. (json/encode event-data))))))

(deftest ai-service-event-shape-test
  (testing "an ai_service_event carries the details of one event and nothing else"
    (let [event (fn [name details]
                  {:hashed-metabase-license-token "token"
                   :request-id                    "request"
                   :source                        "metabot_agent"
                   :event                         name
                   :event-details                 details})
          tool  {"tool_name" "search" "step" 1 "error_class" "validation" "error_code" "invalid-arguments"}
          turn  {"finish_reason" "stop" "steps" 2}
          ;; what a turn adds once its agent is initialized: its prompt fingerprint
          fingerprinted-turn (assoc turn
                                    "prompt_template"         "internal.selmer"
                                    "prompt_template_hash"    (apply str (repeat 64 "a"))
                                    "tools_hash"              (apply str (repeat 64 "b"))
                                    "tool_names"              ["read_resource" "search"]
                                    "has_custom_instructions" true)]
      (with-fake-snowplow-collector
        (is (true? (snowplow/track-event! :snowplow/ai_service_event (event "agent_used_tool" tool) nil)))
        (testing "a tool event names the repair passes that changed the query, or none"
          (doseq [repairs [[] ["rewrite-operator-name-aliases" "swap-between-bounds"]]]
            (is (true? (snowplow/track-event! :snowplow/ai_service_event
                                              (event "agent_used_tool" {"tool_name" "construct_notebook_query"
                                                                        "step"      1
                                                                        "repairs"   repairs})
                                              nil))))
          (is (= [[] ["rewrite-operator-name-aliases" "swap-between-bounds"]]
                 (->> (pop-event-data-and-user-id!)
                      (keep #(get-in % [:data "event_details" "repairs"])))))
          (is (thrown? clojure.lang.ExceptionInfo
                       (snowplow/track-event! :snowplow/ai_service_event
                                              (event "agent_used_tool" {"tool_name" "x" "repairs" "a,b"}) nil))
              "a string in place of the list"))
        (is (true? (snowplow/track-event! :snowplow/ai_service_event (event "agent_used_tool" tool) nil)))
        (is (true? (snowplow/track-event! :snowplow/ai_service_event (event "agent_turn_finished" turn) nil)))
        (testing "a turn event with the prompt fingerprint is valid for the published 1-0-0 schema, with no new version"
          (is (true? (snowplow/track-event! :snowplow/ai_service_event
                                            (event "agent_turn_finished" fingerprinted-turn) nil)))
          (let [[data] (->> (pop-event-data-and-user-id!)
                            (map :data)
                            (filter #(contains? (get % "event_details") "tools_hash")))]
            (is (= fingerprinted-turn (get data "event_details")))
            (is (= "1-0-0" (#'snowplow/schema->version :snowplow/ai_service_event)))
            (is (nil? (ai-service-event-schema-violation data)))
            (is (some? (ai-service-event-schema-violation (assoc data "tools_hash" "top-level")))
                "the validator refuses a field the schema does not declare")))
        (is (true? (snowplow/track-event! :snowplow/ai_service_event (event "agent_used_tool" tool) nil)))
        (is (true? (snowplow/track-event! :snowplow/ai_service_event (event "agent_turn_finished" turn) nil)))
        ;; the collector also holds new_instance_created
        (is (= ["agent_used_tool" "agent_turn_finished"]
               (->> (pop-event-data-and-user-id!)
                    (map #(get-in % [:data "event"]))
                    (filter #{"agent_used_tool" "agent_turn_finished"})))))
      (is (thrown? clojure.lang.ExceptionInfo
                   (snowplow/track-event! :snowplow/ai_service_event (event "agent_used_tool" (merge tool turn)) nil))
          "details of two events in one")
      (is (thrown? clojure.lang.ExceptionInfo
                   (snowplow/track-event! :snowplow/ai_service_event
                                          (event "agent_turn_finished" (assoc turn "tokens" 1)) nil))
          "a key no event declares"))))

(deftest ^:parallel http-timeouts-test
  (testing "the Snowplow HTTP client has finite timeouts"
    (let [^RequestConfig config (#'snowplow/request-config)]
      ;; Apache HttpClient reads any non-positive value as "wait forever".
      (is (pos? (.getConnectTimeout config))
          "connect timeout must be finite")
      (is (pos? (.getSocketTimeout config))
          "socket timeout must be finite")
      (is (pos? (.getConnectionRequestTimeout config))
          "connection-request timeout must be finite")
      (testing "and still sets the cookie policy (PR #24579)"
        (is (= CookieSpecs/STANDARD (.getCookieSpec config)))))))

(deftest ^:parallel unresponsive-collector-test
  (testing "a collector that accepts connections but never responds cannot hold an emitter thread indefinitely"
    ;; A `ServerSocket` nobody ever calls `.accept` on still completes the TCP handshake out of its backlog, so this
    ;; is a connected socket that will never produce a response.
    (with-open [blackhole (ServerSocket. 0 1 (InetAddress/getLoopbackAddress))]
      (let [^ApacheHttpClientAdapter adapter (#'snowplow/http-client-adapter
                                              (str "http://127.0.0.1:" (.getLocalPort blackhole)))
            event    (SelfDescribingJson. "iglu:com.metabase/instance/jsonschema/1-1-2" {})
            response (future (.post adapter event))
            result   (deref response 15000 ::never-returned)]
        (future-cancel response)
        (is (= -1 result)
            "the POST should report a failed request rather than block forever")))))
