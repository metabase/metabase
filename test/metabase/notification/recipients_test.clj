(ns metabase.notification.recipients-test
  (:require
   [clojure.test :refer :all]
   [metabase.mcp.db :as mcp.db]
   [metabase.mcp.v2.projections :as projections]
   [metabase.mcp.v2.redaction :as redaction]
   [metabase.notification.api :as notification.api]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models.notification]
   [metabase.notification.recipients :as notification.recipients]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private unfiltered-message
  (str "Recipients of an alert reached the JSON encoder or a response without being filtered for the reader. This is a "
       "bug in Metabase's code, not in the request. A response must get the alert from "
       "metabase.notification.recipients/visible-notifications. A log or a task history must leave the recipients out."))

(defn- alert-body
  [card-id user-ids]
  {:payload_type  "notification/card"
   :payload       {:card_id card-id :send_condition "has_result" :send_once false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [{:channel_type "channel/email"
                    :recipients   (mapv (fn [id] {:type "notification-recipient/user" :user_id id}) user-ids)}]})

(defn- refusal
  "The message and status code of what `thunk` throws, or :no-throw."
  [thunk]
  (try (thunk) :no-throw
       (catch clojure.lang.ExceptionInfo e {:message (ex-message e) :status-code (:status-code (ex-data e))})))

(def ^:private refused
  {:message unfiltered-message :status-code 500})

(defn- user-ids
  "The user ids among the recipients of `notification`, or of the legacy alert's channels."
  [{:keys [handlers channels]}]
  (set (concat (keep :user_id (mapcat :recipients handlers))
               (keep :id (mapcat :recipients channels)))))

(defn- skip-the-filter
  "A stand-in for [[notification.recipients/visible-notifications]] that returns the notifications unfiltered: a read
  path written without the filter."
  [_viewer & args]
  (last args))

(defn- response
  "The status and the body of a GET of `path` by Rasta."
  [path]
  (select-keys (mt/client-full-response (mt/user->credentials :rasta) :get path) [:status :body]))

(deftest a-read-that-skips-the-filter-fails-test
  (testing "A hydrated recipient of an alert reaches no response unless visible-notifications filtered it"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [ids      (set (map mt/user->id [:rasta :lucky]))
              {id :id} (mt/user-http-request :crowberto :post 200 "notification" (alert-body card-id ids))
              hydrated (notification.api/get-notification id)
              filtered (mt/with-current-user (mt/user->id :rasta)
                         (first (notification.recipients/visible-notifications (models.notification/current-viewer)
                                                                               [hydrated])))]
          (testing "premise: the hydration gives recipient rows"
            (is (every? #(t2/instance-of? :model/NotificationRecipient %) (mapcat :recipients (:handlers hydrated)))))
          (testing "control: through the filter, each path shows both users"
            (is (= ids (user-ids (json/decode+kw (json/encode filtered)))))
            (is (= ids (user-ids (:body (response (str "notification/" id))))))
            (is (= ids (user-ids (:body (response (str "alert/" id)))))))
          (testing "the JSON encoder refuses a recipient row"
            (is (= refused (refusal #(json/encode hydrated)))))
          (testing "the MCP projection refuses a recipient row"
            (is (= refused (refusal #(projections/notification-row (mcp.db/hydrate-notification hydrated))))))
          (mt/with-dynamic-fn-redefs [notification.recipients/visible-notifications skip-the-filter]
            (doseq [[path-name path] {"a plain JSON endpoint"        (str "notification/" id)
                                      "the deprecated alert endpoint" (str "alert/" id)}]
              (testing (str path-name " answers a 500 with the guard's message, and no recipient")
                (let [{:keys [status body]} (response path)]
                  (is (= [500 unfiltered-message] [status (:message body)]))
                  (is (empty? (user-ids body))))))
            (testing "an MCP alert read refuses the alert in its projection"
              (is (= refused (refusal #(mt/with-current-user (mt/user->id :rasta)
                                         (projections/notification-row
                                          (redaction/hydrate-and-redact-notification hydrated)))))))))))))

(defn- wrapped-route-result
  "What a route that answers `body`, wrapped in [[notification.api/+recipients-filtered]], passes on:
  `[:respond status]` or `[:raise message]`."
  [body]
  (let [result (promise)
        route  (notification.api/+recipients-filtered
                (fn [_request respond _raise] (respond {:status 200 :body body})))]
    (route {} #(deliver result [:respond (:status %)]) #(deliver result [:raise (ex-message %)]))
    @result))

(deftest every-route-under-the-group-is-checked-test
  (testing "+recipients-filtered refuses an unfiltered recipient in the body of any route it wraps"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [{id :id} (mt/user-http-request :crowberto :post 200 "notification"
                                             (alert-body card-id [(mt/user->id :rasta)]))
              hydrated (notification.api/get-notification id)]
          (testing "a body nested in a map, as a route that answers a page of alerts builds it"
            (is (= [:raise unfiltered-message] (wrapped-route-result {:data [hydrated] :total 1}))))
          (testing "control: a body with the recipients shown as plain maps"
            (is (= [:respond 200]
                   (wrapped-route-result
                    {:data [(notification.tu/plain-recipients hydrated)]})))))))))

(deftest the-filter-does-not-fail-open-test
  (testing "When the check cannot decide, visible-notifications throws and shows no recipient"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [{id :id} (mt/user-http-request :crowberto :post 200 "notification"
                                             (alert-body card-id (mapv mt/user->id [:rasta :lucky])))]
          (testing "control: the read succeeds"
            (mt/user-http-request :rasta :get 200 (str "notification/" id)))
          (mt/with-dynamic-fn-redefs [notification.db/users-by-id (fn [_] (throw (ex-info "the app DB is down" {})))]
            (testing "the check's read fails"
              (is (= "Could not decide which recipients the viewer may see"
                     (:message (mt/user-http-request :rasta :get 500 (str "notification/" id))))))))))))
