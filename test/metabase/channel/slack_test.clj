(ns metabase.channel.slack-test
  (:require
   [clj-http.fake :as http-fake]
   [clojure.set :as s]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.channel.impl.slack :as channel.impl.slack]
   [metabase.channel.render.core :as channel.render]
   [metabase.channel.rest.api.slack :as channel.api.slack]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as slack]
   [metabase.events.core :as events]
   [metabase.global-system.mutable-component :as mc]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
   [toucan2.core :as t2])
  (:import
   (java.nio.charset Charset)
   (org.apache.http NameValuePair)
   (org.apache.http.client.utils URLEncodedUtils)))

(use-fixtures :once (fixtures/initialize :notifications))

(defn- lookups-handle []
  @#'slack/lookups)

(defn- with-fresh-lookups
  "Call `thunk` with an empty memory of Slack name lookups."
  [thunk]
  (mc/with-bindings* {(lookups-handle) {}} thunk))

(use-fixtures :each with-fresh-lookups)

(set! *warn-on-reflection* true)

(defn- parse-query-string [query-string]
  (into {} (for [^NameValuePair pair (URLEncodedUtils/parse (str query-string) (Charset/forName "UTF-8"))]
             [(keyword (.getName pair)) (.getValue pair)])))

(defn- mock-paged-response-body [{:keys [query-string], :as request} response-body]
  (if (string? response-body)
    (recur request (json/decode+kw response-body))
    (let [{:keys [cursor]} (parse-query-string query-string)]
      ;; if the mock handler is called without a `cursor` param, return response with a `next_cursor`; if passed that
      ;; `cursor`, remove the `next_cursor`. That way we should get two pages total for testing paging
      (if (seq cursor)
        (m/dissoc-in response-body [:response_metadata :next_cursor])
        response-body))))

(defn- mock-conversations-response-body [request]
  (mock-paged-response-body request (slurp "./test_resources/slack_channels_response.json")))

(defn- mock-conversations []
  (:channels (mock-conversations-response-body nil)))

(def ^:private conversations-endpoint #"^https://slack\.com/api/conversations\.list.*")

(defn- mock-200-response [body]
  {:status 200
   :body   (if (string? body)
             body
             (json/encode body))})

(defn- test-no-auth-token!
  "Test that a Slack API endpoint function returns `nil` if a Slack API token isn't configured."
  [endpoint thunk]
  (http-fake/with-fake-routes {endpoint (fn [_]
                                          (throw (Exception. "Failure, route should not have been invoked")))}
    (testing "should return nil if no Slack token has been configured"
      (mt/with-temporary-setting-values [slack-app-token nil]
        (is (= nil
               (not-empty (thunk))))))))

(defn- test-invalid-auth-token!
  "Test that a Slack API endpoint function throws an Exception if an invalid Slack API token is set."
  [endpoint thunk]
  (testing "should throw Exception if auth token is invalid"
    (http-fake/with-fake-routes {endpoint (constantly
                                           (mock-200-response {:ok    false
                                                               :error "invalid_auth"}))}
      ;; already marked invalid, so no email to the admins is queued: sent later, it lands in another test's inbox
      (mt/with-temporary-setting-values [slack-app-token    "test-token"
                                         slack-token-valid? false]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Slack API error: invalid_auth"
             (thunk)))
        (let [expected-error-markers (set {:error-code "invalid_auth" :error-type :slack/invalid-token})]
          (try
            (thunk)
            (catch clojure.lang.ExceptionInfo e
              (is (s/subset? expected-error-markers (set (ex-data e)))))))))))

(defn- test-auth!
  "Test that a Slack API `endpoint` function works as expected when Slack token is missing or invalid."
  [endpoint thunk]
  (doseq [f [test-no-auth-token! test-invalid-auth-token!]]
    (f endpoint thunk)))

(deftest conversations-list-test
  (testing "conversations-list"
    (test-auth! conversations-endpoint slack/conversations-list)
    (testing ":private_channel flag determines the \"types\" param sent to slack"
      (are [opts conversation-types]
           (let [request (atom nil)]
             (http-fake/with-fake-routes
               {conversations-endpoint
                (fn [req]
                  (reset! request req)
                  (mock-200-response (mock-conversations-response-body req)))}
               (mt/with-temporary-setting-values [slack-app-token "test-token"]
                 (slack/conversations-list opts)))
             (let [{:keys [query-string]} @request
                   {:keys [types]}        (parse-query-string query-string)]
               (= conversation-types types)))
        {}                        "public_channel"
        {:private-channels false} "public_channel"
        {:private-channels true}  "public_channel,private_channel"))
    (testing "should be able to fetch channels and paginate"
      (http-fake/with-fake-routes {conversations-endpoint (comp mock-200-response mock-conversations-response-body)}
        (let [expected-result (map slack/channel-transform
                                   (concat (mock-conversations) (mock-conversations)))]
          (mt/with-temporary-setting-values [slack-app-token "test-token"]
            (is (= expected-result
                   (slack/conversations-list)))))))))

(deftest auth-test-test
  (let [endpoint #"^https://slack\.com/api/auth\.test.*"]
    (test-auth! endpoint slack/auth-test)
    (testing "returns the response when the token is valid"
      (http-fake/with-fake-routes {endpoint (constantly (mock-200-response {:ok true, :user_id "U123"}))}
        (mt/with-temporary-setting-values [slack-app-token "test-token"]
          (is (=? {:ok true, :user_id "U123"} (slack/auth-test)))))))
  (testing "a rejected token is neither marked invalid nor reported to the admins"
    (http-fake/with-fake-routes {#"^https://slack\.com/api/auth\.test.*" (constantly (mock-200-response {:ok false, :error "invalid_auth"}))}
      (mt/with-temporary-setting-values [slack-app-token    "test-token"
                                         slack-token-valid? true]
        (let [published (atom [])]
          (with-redefs [events/publish-event! (fn [topic _] (swap! published conj topic))]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"invalid_auth" (slack/auth-test))))
          (is (empty? @published))
          (is (true? (channel.settings/slack-token-valid?))))))))

(deftest slack-error-type-test
  (mt/with-temporary-setting-values [slack-app-token "test-token"]
    (doseq [[description response expected-type]
            (concat
             (for [code ["not_in_channel" "missing_scope" "invalid_arguments" "invalid_channel"
                         "posting_to_channel_denied" "file_type_not_allowed"]]
               [code (mock-200-response {:ok false, :error code}) :slack/rejected])
             [["HTTP 429"       {:status 429, :headers {"Retry-After" "30"}, :body ""}   :slack/rate-limited]
              ["internal_error" (mock-200-response {:ok false, :error "internal_error"}) :slack/unknown]])]
      (testing description
        (http-fake/with-fake-routes {#"^https://slack\.com/api/chat\.postMessage.*" (constantly response)}
          (is (= expected-type
                 (try
                   (slack/post-chat-message! {:channel "C0123", :text "hi"})
                   nil
                   (catch clojure.lang.ExceptionInfo e
                     (:error-type (ex-data e)))))))))))

(deftest valid-token?-test
  (testing "valid-token?"
    ;; should ignore the value of `slack-app-token` setting
    (doseq [setting-value ["test-token" nil]]
      (mt/with-temporary-setting-values [slack-app-token setting-value]
        (http-fake/with-fake-routes {conversations-endpoint (fn [{:keys [headers], :as request}]
                                                              (is (= "Bearer\nabc"
                                                                     (get headers "Authorization")))
                                                              (mock-200-response (mock-conversations-response-body request)))}
          (is (true?
               (slack/valid-token? "abc"))))
        (testing "invalid token should return false"
          (http-fake/with-fake-routes {conversations-endpoint (constantly
                                                               (mock-200-response {:ok    false
                                                                                   :error "invalid_auth"}))}
            (is (= false
                   (slack/valid-token? "abc")))))
        (testing "other error should be thrown as an Exception"
          (http-fake/with-fake-routes {conversations-endpoint (constantly
                                                               (mock-200-response {:ok    false
                                                                                   :error "some_other_error"}))}
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"Slack API error: some_other_error"
                 (slack/valid-token? "abc")))))))))

(defn- mock-users-response-body [request]
  (mock-paged-response-body request (slurp "./test_resources/slack_users_response.json")))

(defn- mock-users []
  (:members (mock-users-response-body nil)))

(def ^:private users-endpoint #"^https://slack\.com/api/users\.list.*")

(deftest users-list-test
  (testing "users-list"
    (test-auth! users-endpoint slack/users-list)
    (testing "should be able to fetch list of users and page"
      (http-fake/with-fake-routes {users-endpoint (comp mock-200-response mock-users-response-body)}
        (let [expected-result (map slack/user-transform
                                   (concat (mock-users) (mock-users)))]
          (mt/with-temporary-setting-values [slack-app-token "test-token"]
            (is (= expected-result
                   (slack/users-list)))))))))

(deftest users-list-drops-deleted-users-and-bots-test
  (http-fake/with-fake-routes {users-endpoint (constantly
                                               (mock-200-response
                                                {:ok      true
                                                 :members [{:id "U1" :name "active"}
                                                           {:id "U2" :name "gone" :deleted true}
                                                           {:id "U3" :name "robot" :is_bot true}]}))}
    (mt/with-temporary-setting-values [slack-app-token "test-token"]
      (is (= ["active"] (map :name (slack/users-list)))))))

(deftest upload-file!-test
  (testing "upload-file!"
    (let [image-bytes (.getBytes "fake-picture")
          filename    "wow.gif"
          upload-url  "https://files.slack.com/upload/v1/CwABAAAAWgoAAZnBg"
          fake-upload-routes {#"^https://slack.com/api/files\.getUploadURLExternal.*"
                              (fn [_] (mock-200-response {:ok         true
                                                          :upload_url upload-url
                                                          :file_id    "DDDDDDDDD-EEEEEEEEE"}))

                              upload-url
                              (fn [_] (mock-200-response "OK"))

                              #"^https://slack.com/api/files\.completeUploadExternal.*"
                              (fn [_] (mock-200-response (slurp "./test_resources/slack_upload_file_response.json")))}]
      ;; Slack app token requires joining the `metabase_files` channel before uploading a file
      (http-fake/with-fake-routes
        (assoc fake-upload-routes
               #"^https://slack.com/api/conversations\.join.*"
               (fn [_] (mock-200-response (slurp "./test_resources/slack_conversations_join_response.json"))))
        (mt/with-temporary-setting-values [slack-app-token "test-token"]
          (is (= {:url "https://files.slack.com/files-pri/DDDDDDDDD-EEEEEEEEE/wow.gif"
                  :id "DDDDDDDDD-EEEEEEEEE"}
                 (slack/upload-file! image-bytes filename))))))))

(deftest upload-file-to-channel!-test
  (testing "upload-file-to-channel! shares the file into the given channel via channel_id"
    (let [file-bytes   (.getBytes "fake-pdf")
          filename     "dashboard.pdf"
          upload-url   "https://files.slack.com/upload/v1/CwABAAAAWgoAAZnBg"
          complete-req (atom nil)
          join-req     (atom nil)
          fake-routes  {#"^https://slack.com/api/files\.getUploadURLExternal.*"
                        (fn [_] (mock-200-response {:ok         true
                                                    :upload_url upload-url
                                                    :file_id    "DDDDDDDDD-EEEEEEEEE"}))

                        upload-url
                        (fn [_] (mock-200-response "OK"))

                        #"^https://slack.com/api/files\.completeUploadExternal.*"
                        (fn [req]
                          (reset! complete-req req)
                          (mock-200-response (slurp "./test_resources/slack_upload_file_response.json")))}]
      (http-fake/with-fake-routes
        (assoc fake-routes
               #"^https://slack.com/api/conversations\.join.*"
               (fn [req]
                 (reset! join-req req)
                 (mock-200-response (slurp "./test_resources/slack_conversations_join_response.json"))))
        (mt/with-temporary-setting-values [slack-app-token "test-token"]
          (is (nil? (slack/upload-file-to-channel! file-bytes filename "C0CHANNEL" "*Aviary KPIs*")))
          (testing "joins the channel first (file sharing requires membership)"
            (is (= "C0CHANNEL"
                   (:channel (parse-query-string (:query-string @join-req))))))
          (testing "shares the file into the channel with its caption as the message comment"
            (let [params (parse-query-string (:query-string @complete-req))]
              (is (= "C0CHANNEL" (:channel_id params)))
              (is (= "*Aviary KPIs*" (:initial_comment params))))))))))

(deftest upload-file-to-channel!-user-dm-test
  (testing "upload-file-to-channel! shares the file straight to a user ID via `channels`"
    ;; `files.completeUploadExternal` rejects a user ID in `channel_id` (`invalid_arguments`), but its `channels`
    ;; parameter takes one and opens the DM itself — no `im:write`, and no DM need already exist (#78262).
    (let [file-bytes   (.getBytes "fake-pdf")
          filename     "dashboard.pdf"
          upload-url   "https://files.slack.com/upload/v1/CwABAAAAWgoAAZnBg"
          complete-req (atom nil)
          post-called? (atom false)
          open-called? (atom false)
          join-called? (atom false)
          fake-routes  {#"^https://slack.com/api/chat\.postMessage.*"
                        (fn [_] (reset! post-called? true) (mock-200-response {:ok true :channel "D0DM45678"}))

                        #"^https://slack.com/api/conversations\.open.*"
                        (fn [_] (reset! open-called? true) (mock-200-response {:ok true :channel {:id "D0DM45678"}}))

                        #"^https://slack.com/api/conversations\.join.*"
                        (fn [_] (reset! join-called? true)
                          (mock-200-response (slurp "./test_resources/slack_conversations_join_response.json")))

                        #"^https://slack.com/api/files\.getUploadURLExternal.*"
                        (fn [_] (mock-200-response {:ok         true
                                                    :upload_url upload-url
                                                    :file_id    "DDDDDDDDD-EEEEEEEEE"}))

                        upload-url
                        (fn [_] (mock-200-response "OK"))

                        #"^https://slack.com/api/files\.completeUploadExternal.*"
                        (fn [req]
                          (reset! complete-req req)
                          (mock-200-response (slurp "./test_resources/slack_upload_file_response.json")))}]
      (http-fake/with-fake-routes fake-routes
        (mt/with-temporary-setting-values [slack-app-token "test-token"]
          (is (nil? (slack/upload-file-to-channel! file-bytes filename "U0USER123" "*Aviary KPIs*")))
          (testing "shares to the user ID itself, with the caption as the file's message"
            (let [params (parse-query-string (:query-string @complete-req))]
              (is (= "U0USER123" (:channels params)))
              (is (= "*Aviary KPIs*" (:initial_comment params)))
              (testing "and never as channel_id, which rejects user IDs"
                (is (nil? (:channel_id params))))))
          (testing "needs no separate call to open or join the conversation"
            (is (false? @post-called?))
            (is (false? @open-called?))
            (is (false? @join-called?))))))))

(deftest upload-file-to-channel!-resolves-display-name-test
  (testing "a legacy display name (\"@bob\") with no stored ID resolves to its user ID via the cache, then DMs them"
    ;; Subscriptions created before channel-ID storage (GDGT-232) fall back to the display-name `:value`; "@bob" must
    ;; resolve to its `U…` ID through find-cached-slack-channel-or-username before the user-vs-channel routing.
    (let [file-bytes   (.getBytes "fake-pdf")
          filename     "dashboard.pdf"
          upload-url   "https://files.slack.com/upload/v1/CwABAAAAWgoAAZnBg"
          complete-req (atom nil)
          fake-routes  {#"^https://slack.com/api/files\.getUploadURLExternal.*"
                        (fn [_] (mock-200-response {:ok true :upload_url upload-url :file_id "DDDDDDDDD-EEEEEEEEE"}))

                        upload-url
                        (fn [_] (mock-200-response "OK"))

                        #"^https://slack.com/api/files\.completeUploadExternal.*"
                        (fn [req]
                          (reset! complete-req req)
                          (mock-200-response (slurp "./test_resources/slack_upload_file_response.json")))}]
      (http-fake/with-fake-routes fake-routes
        (mt/with-temporary-setting-values [slack-app-token                     "test-token"
                                           slack-cached-channels-and-usernames {:channels [{:display-name "@bob"
                                                                                            :name         "bob"
                                                                                            :id           "U0BOB1234"
                                                                                            :type         "user"}]}]
          (slack/upload-file-to-channel! file-bytes filename "@bob" "*Aviary KPIs*")
          (testing "shares to the resolved user ID, not the raw \"@bob\""
            (is (= "U0BOB1234" (:channels (parse-query-string (:query-string @complete-req)))))))))))

(defn- slack-method-route [method]
  (re-pattern (str "^https://slack\\.com/api/" (str/replace method "." "\\.") ".*")))

(def ^:private rate-limited-response
  {:status 429, :headers {"Retry-After" "30"}, :body ""})

(defn- paged-list-route
  "A fake `method` that serves `pages` under `results-key`, one page per cursor, and answers 429 for a page that is
  `:rate-limited`."
  [record! method results-key pages]
  (fn [req]
    (let [params (record! method req)
          page   (parse-long (or (:cursor params) "0"))
          data   (nth pages page)]
      (if (= :rate-limited data)
        rate-limited-response
        (mock-200-response (cond-> {:ok true, results-key data}
                             (< (inc page) (count pages))
                             (assoc :response_metadata {:next_cursor (str (inc page))})))))))

(defn- recipient-routes
  "Fake Slack routes for sharing a file with a recipient. `auth.test` answers with `scopes` (or 429 for
  `:rate-limited`), `conversations.list` and `users.list` serve `channel-pages` and `user-pages`,
  `conversations.join` answers `join-response` (a response, or a fn that returns or throws one; ok by default), and
  `files.completeUploadExternal` rejects a `channel_id` that isn't an ID, as Slack does. Its reply has an empty
  `filetype`, as Slack's often does before the file is processed. Each Slack API call is appended to `calls` as
  `[method params]`; the push of the file bytes to the upload URL is not."
  [calls & {:keys [scopes channel-pages user-pages join-response]
            :or   {scopes        "channels:read,groups:read,users:read"
                   channel-pages [[]]
                   user-pages    [[]]}}]
  (let [upload-url "https://files.slack.com/upload/v1/CwABAAAAWgoAAZnBg"
        record!    (fn [method req]
                     (let [params (parse-query-string (:query-string req))]
                       (swap! calls conj [method params])
                       params))]
    {(slack-method-route "auth.test")
     (fn [req]
       (record! "auth.test" req)
       (if (= :rate-limited scopes)
         rate-limited-response
         {:status 200, :body (json/encode {:ok true}), :headers {"x-oauth-scopes" scopes}}))

     conversations-endpoint
     (paged-list-route record! "conversations.list" :channels channel-pages)

     users-endpoint
     (paged-list-route record! "users.list" :members user-pages)

     (slack-method-route "conversations.join")
     (fn [req]
       (record! "conversations.join" req)
       (if (fn? join-response)
         (join-response)
         (or join-response (mock-200-response {:ok true, :channel {:id "C0JOINED"}}))))

     (slack-method-route "files.getUploadURLExternal")
     (fn [req]
       (record! "files.getUploadURLExternal" req)
       (mock-200-response {:ok true, :upload_url upload-url, :file_id "F0FILE123"}))

     upload-url
     (fn [_] (mock-200-response "OK"))

     (slack-method-route "files.completeUploadExternal")
     (fn [req]
       (let [{:keys [channel_id]} (record! "files.completeUploadExternal" req)]
         (if (and channel_id (not (re-matches #"^[CGD][A-Z0-9]+$" channel_id)))
           (mock-200-response {:ok false, :error "invalid_arguments"})
           (mock-200-response {:ok true, :files [{:id "F0FILE123", :filetype ""}]}))))}))

(defn- params-of
  "The params of each recorded call to `method`."
  [calls method]
  (keep (fn [[method-name params]] (when (= method method-name) params)) @calls))

(defn- methods-called [calls]
  (set (map first @calls)))

(defn- share!
  "Share a fake PDF with `recipient`, with a caption."
  [recipient]
  (slack/upload-file-to-channel! (.getBytes "fake-pdf") "dashboard.pdf" recipient "*Aviary KPIs*"))

(defn- share-error-type!
  "Share a fake PDF with `recipient`, and return the `:error-type` it throws, or `::no-error`."
  [recipient]
  (try
    (share! recipient)
    ::no-error
    (catch clojure.lang.ExceptionInfo e
      (:error-type (ex-data e)))))

(def ^:private europe-channel {:display-name "#europe", :name "europe", :id "C0EUROPE", :type "channel"})

(deftest upload-file-to-channel!-resolves-uncached-channel-name-test
  (doseq [[scopes expected-types] [["channels:read"             "public_channel"]
                                   ["channels:read,groups:read" "public_channel,private_channel"]]]
    (testing (str "a #name missing from the cache is looked up, with scopes " scopes)
      (with-fresh-lookups
        (fn []
          (let [calls (atom [])]
            (http-fake/with-fake-routes-in-isolation
              (recipient-routes calls
                                :scopes        scopes
                                :channel-pages [[{:id "C0OTHER", :name "other"} {:id "C0EUROPE", :name "europe"}]])
              (mt/with-temporary-setting-values [slack-app-token                     "test-token"
                                                 slack-cached-channels-and-usernames {:channels []}]
                (is (nil? (share! "#Europe ")))
                (testing "asks for private channels only with groups:read"
                  (is (= [expected-types] (map :types (params-of calls "conversations.list")))))
                (testing "joins the resolved ID, then shares into it with one complete call and no polling"
                  (is (= ["C0EUROPE"] (map :channel (params-of calls "conversations.join"))))
                  (is (=? [{:channel_id "C0EUROPE", :initial_comment "*Aviary KPIs*"}]
                          (params-of calls "files.completeUploadExternal")))))))))))
  (testing "a value with no prefix"
    (testing "resolves to the ID of the cached entry of that name"
      (let [calls (atom [])]
        (http-fake/with-fake-routes-in-isolation (recipient-routes calls)
          (mt/with-temporary-setting-values [slack-app-token                     "test-token"
                                             slack-cached-channels-and-usernames {:channels [europe-channel]}]
            (is (nil? (share! "europe")))
            (is (=? [{:channel_id "C0EUROPE"}] (params-of calls "files.completeUploadExternal")))
            (is (not (contains? (methods-called calls) "conversations.list")))))))
    (testing "is sent as it is when it isn't cached, with no lookup"
      (let [calls (atom [])]
        (http-fake/with-fake-routes-in-isolation
          (recipient-routes calls :channel-pages [[{:id "C0EUROPE", :name "europe"}]])
          (mt/with-temporary-setting-values [slack-app-token                     "test-token"
                                             slack-cached-channels-and-usernames {:channels []}]
            (is (= :slack/rejected (share-error-type! "europe")))
            (is (= ["europe"] (map :channel_id (params-of calls "files.completeUploadExternal"))))
            (is (not-any? #{"auth.test" "conversations.list" "users.list"} (methods-called calls))))))))
  (testing "a prefix with no name fails without a lookup or an upload"
    (doseq [recipient ["#" "@" "#  "]]
      (testing (pr-str recipient)
        (let [calls (atom [])]
          (http-fake/with-fake-routes-in-isolation (recipient-routes calls)
            (mt/with-temporary-setting-values [slack-app-token                     "test-token"
                                               slack-cached-channels-and-usernames {:channels []}]
              (is (= :slack/channel-not-found (share-error-type! recipient)))
              (is (empty? @calls)))))))))

(deftest upload-file-to-channel!-resolves-uncached-user-name-test
  (testing "an @name missing from the cache is looked up in users.list and shared to the user ID"
    (let [calls (atom [])]
      (http-fake/with-fake-routes-in-isolation
        (recipient-routes calls :user-pages [[{:id "U0GONE123", :name "bob", :deleted true}
                                              {:id "U0BOB1234", :name "bob"}]])
        (mt/with-temporary-setting-values [slack-app-token                     "test-token"
                                           slack-cached-channels-and-usernames {:channels []}]
          (is (nil? (share! "@bob")))
          (let [[params :as all-params] (params-of calls "files.completeUploadExternal")]
            (is (= 1 (count all-params)))
            (is (= "U0BOB1234" (:channels params)))
            (is (nil? (:channel_id params))))
          (is (not-any? #(str/starts-with? % "conversations.") (methods-called calls)))))))
  (testing "without users:read, an @name fails without reading users.list"
    (with-fresh-lookups
      (fn []
        (let [calls (atom [])]
          (http-fake/with-fake-routes-in-isolation
            (recipient-routes calls
                              :scopes     "channels:read,groups:read"
                              :user-pages [[{:id "U0BOB1234", :name "bob"}]])
            (mt/with-temporary-setting-values [slack-app-token                     "test-token"
                                               slack-cached-channels-and-usernames {:channels []}]
              (is (= :slack/channel-not-found (share-error-type! "@bob")))
              (is (not-any? #{"users.list" "files.getUploadURLExternal" "files.completeUploadExternal"}
                            (methods-called calls))))))))))

(deftest lookup-memory-test
  (mt/with-temporary-setting-values [slack-app-token                     "test-token"
                                     slack-cached-channels-and-usernames {:channels []}]
    (testing "a found name is looked up once across two sends"
      (with-fresh-lookups
        (fn []
          (let [calls (atom [])]
            (http-fake/with-fake-routes-in-isolation
              (recipient-routes calls :channel-pages [[{:id "C0EUROPE", :name "europe"}]])
              (share! "#europe")
              (share! "#Europe")
              (is (= 1 (count (params-of calls "conversations.list"))))
              (is (= ["C0EUROPE" "C0EUROPE"] (map :channel_id (params-of calls "files.completeUploadExternal"))))
              (is (=? {"#europe" {:id "C0EUROPE"}} @(lookups-handle))))))))
    (testing "a name that isn't found fails before any upload call, and is remembered"
      (with-fresh-lookups
        (fn []
          (let [calls (atom [])]
            (http-fake/with-fake-routes-in-isolation
              (recipient-routes calls :channel-pages [[{:id "C0EUROPE", :name "europe"}]])
              (is (= :slack/channel-not-found (share-error-type! "#nowhere")))
              (is (not-any? #{"conversations.join" "files.getUploadURLExternal" "files.completeUploadExternal"}
                            (methods-called calls)))
              (is (=? {"#nowhere" {:id nil}} @(lookups-handle)))
              (reset! calls [])
              (is (= :slack/channel-not-found (share-error-type! "#nowhere")))
              (is (empty? @calls)))))))
    (testing "a channel result never answers a user lookup"
      (with-fresh-lookups
        (fn []
          (let [calls (atom [])]
            (http-fake/with-fake-routes-in-isolation
              (recipient-routes calls
                                :channel-pages [[{:id "C0BOB1234", :name "bob"}]]
                                :user-pages    [[{:id "U0BOB1234", :name "bob"}]])
              (share! "#bob")
              (share! "@bob")
              (is (= 1 (count (params-of calls "users.list"))))
              (is (=? {"#bob" {:id "C0BOB1234"}, "@bob" {:id "U0BOB1234"}} @(lookups-handle))))))))
    (testing "a result is not remembered when the token changes during the lookup"
      (with-fresh-lookups
        (fn []
          (let [calls      (atom [])
                routes     (recipient-routes calls :channel-pages [[{:id "C0EUROPE", :name "europe"}]])
                list-route (get routes conversations-endpoint)]
            (http-fake/with-fake-routes-in-isolation
              (assoc routes conversations-endpoint (fn [req]
                                                     (channel.settings/slack-app-token! "new-token")
                                                     (list-route req)))
              (mt/with-temporary-setting-values [slack-app-token "test-token"]
                (share! "#europe")
                (is (= 1 (count (params-of calls "conversations.list"))))
                (is (= {} @(lookups-handle)))))))))
    (testing "an entry older than 10 minutes is not used, and is dropped on the next write"
      (let [stale (t/minus (t/instant) (t/minutes 11))]
        (mc/with-bindings {(lookups-handle) {"#europe" {:id "C0STALE", :at stale}
                                             "#old"    {:id "C0OLD", :at stale}}}
          (let [calls (atom [])]
            (http-fake/with-fake-routes-in-isolation
              (recipient-routes calls :channel-pages [[{:id "C0EUROPE", :name "europe"}]])
              (share! "#europe")
              (is (= ["C0EUROPE"] (map :channel_id (params-of calls "files.completeUploadExternal"))))
              (is (= #{"#europe"} (set (keys @(lookups-handle))))))))))))

(deftest lookup-rate-limited-test
  (mt/with-temporary-setting-values [slack-app-token                     "test-token"
                                     slack-cached-channels-and-usernames {:channels []}]
    (doseq [[description routes] [["on auth.test" {:scopes :rate-limited}]
                                  ["on page 1"    {:channel-pages [:rate-limited]}]
                                  ["on page 2"    {:channel-pages [[{:id "C0OTHER", :name "other"}] :rate-limited]}]]]
      (testing (str "an HTTP 429 " description " fails the send at once and is not remembered")
        (with-fresh-lookups
          (fn []
            (let [calls (atom [])]
              (http-fake/with-fake-routes-in-isolation (recipient-routes calls routes)
                (is (= :slack/lookup-rate-limited (share-error-type! "#europe")))
                (is (= {} @(lookups-handle)))
                (is (not (contains? (methods-called calls) "files.getUploadURLExternal")))))))))))

(deftest join-channel!-test
  (mt/with-temporary-setting-values [slack-app-token "test-token"]
    (doseq [[description join-response temporary?]
            [["HTTP 503"         {:status 503, :body ""}                                                 true]
             ["HTTP 429"         rate-limited-response                                                   true]
             ["a socket timeout" #(throw (java.net.SocketTimeoutException. "Read timed out"))            true]
             ["a refused connection" #(throw (java.net.ConnectException. "Connection refused"))          true]
             ["internal_error"   (mock-200-response {:ok false, :error "internal_error"})                true]
             ["method_not_supported_for_channel_type"
              (mock-200-response {:ok false, :error "method_not_supported_for_channel_type"})            false]
             ["missing_scope"    (mock-200-response {:ok false, :error "missing_scope"})                 false]
             ["HTTP 403"         {:status 403, :body ""}                                                 false]]]
      (testing description
        (let [calls (atom [])]
          (http-fake/with-fake-routes-in-isolation (recipient-routes calls :join-response join-response)
            (if temporary?
              (testing "is rethrown, so nothing is uploaded and the send retries"
                (is (thrown? clojure.lang.ExceptionInfo (share! "C0CHANNEL")))
                (is (not (contains? (methods-called calls) "files.getUploadURLExternal"))))
              (testing "is swallowed, and the upload goes ahead"
                (is (nil? (share! "C0CHANNEL")))
                (is (= ["C0CHANNEL"] (map :channel_id (params-of calls "files.completeUploadExternal"))))))))))))

(deftest cache-search-by-type-test
  (let [europe-user {:display-name "@europe", :name "europe", :id "U0EUROPE1", :type "user"}
        bob-user    {:display-name "@bob", :name "bob", :id "U0BOB1234", :type "user"}
        capital-bob-user {:display-name "@Bob", :name "Bob", :id "U0BOB1234", :type "user"}]
    (mt/with-temporary-setting-values [slack-app-token "test-token"]
      (testing "with a channel and a user of the same name cached, the prefix chooses the entry"
        (mt/with-temporary-setting-values [slack-cached-channels-and-usernames {:channels [europe-channel europe-user]}]
          (let [calls (atom [])]
            (http-fake/with-fake-routes-in-isolation (recipient-routes calls)
              (share! "@europe")
              (share! "#europe")
              (is (= [["U0EUROPE1" nil] [nil "C0EUROPE"]]
                     (map (juxt :channels :channel_id) (params-of calls "files.completeUploadExternal"))))
              (is (not-any? #{"auth.test" "conversations.list" "users.list"} (methods-called calls)))))))
      (testing "a #name is matched in lowercase and an @name as written"
        (mt/with-temporary-setting-values [slack-cached-channels-and-usernames {:channels [europe-channel
                                                                                           capital-bob-user]}]
          (let [calls (atom [])]
            (http-fake/with-fake-routes-in-isolation (recipient-routes calls)
              (share! "#Europe")
              (share! "@Bob")
              (is (= [[nil "C0EUROPE"] ["U0BOB1234" nil]]
                     (map (juxt :channels :channel_id) (params-of calls "files.completeUploadExternal"))))
              (is (not-any? #{"auth.test" "conversations.list" "users.list"} (methods-called calls)))))))
      (testing "a #name with only a user of that name cached is looked up as a channel"
        (mt/with-temporary-setting-values [slack-cached-channels-and-usernames {:channels [bob-user]}]
          (let [calls (atom [])]
            (http-fake/with-fake-routes-in-isolation
              (recipient-routes calls :channel-pages [[{:id "C0BOB1234", :name "bob"}]])
              (share! "#bob")
              (is (= 1 (count (params-of calls "conversations.list"))))
              (is (= ["C0BOB1234"] (map :channel_id (params-of calls "files.completeUploadExternal")))))))))))

(deftest lookup-stops-at-match-test
  (mt/with-temporary-setting-values [slack-app-token                     "test-token"
                                     slack-cached-channels-and-usernames {:channels []}]
    (doseq [[recipient method pages-key entry]
            [["#europe" "conversations.list" :channel-pages (fn [i n] {:id (str "C0" i), :name n})]
             ["@bob"    "users.list"         :user-pages    (fn [i n] {:id (str "U0000000" i), :name n})]]
            :let [target (subs recipient 1)
                  others (fn [from] (map #(entry % (str "other" %)) (range from (+ from 40))))]
            [description pages pages-read]
            [["near the end of page 1" [(concat (others 10) [(entry 99 target)]) (others 60)] 1]
             ["on page 2"              [(others 10) [(entry 99 target)] (others 60)]           2]]]
      (testing (str method ", match " description)
        (with-fresh-lookups
          (fn []
            (let [calls (atom [])]
              (http-fake/with-fake-routes-in-isolation (recipient-routes calls pages-key (mapv vec pages))
                (share! recipient)
                (is (= pages-read (count (params-of calls method))))))))))))

(deftest post-chat-message!-test
  (testing "post-chat-message!"
    (http-fake/with-fake-routes {#"^https://slack.com/api/chat\.postMessage.*" (fn [_]
                                                                                 (mock-200-response (slurp "./test_resources/slack_post_chat_message_response.json")))}
      (let [expected {:ok      true
                      :message {:type    "message"
                                :subtype "bot_message"
                                :text    ":wow:"}}]
        (mt/with-temporary-setting-values [slack-app-token "test-token"]
          (is (=? expected
                  (slack/post-chat-message! {:channel "C94712B6X" :text ":wow:"}))))))))

(deftest post-chat-message!-built-blocks-test
  (testing "post-chat-message! accepts the blocks Metabase builds for card notifications and bug reports"
    (let [card-blocks (mt/with-dynamic-fn-redefs [channel.render/render-pulse-card    (fn [& _] {:attachments {}, :content [:div]})
                                                  channel.render/png-from-render-info (fn [& _] (byte-array [1]))
                                                  slack/upload-file!                  (fn [_ _] {:id "F0CARD"})]
                        (mt/with-temporary-setting-values [site-url "a.com"]
                          (#'channel.impl.slack/part->sections! {:type :card, :card {:id 1, :name "Card"}})))
          bug-blocks  (#'channel.api.slack/create-slack-message-blocks
                       {:url "https://test.com", :description "Broken", :bugReportDetails {}}
                       {:id "F0BUG", :url "https://files.slack.com/files-pri/123/diagnostic.json"})]
      (is (=? [{:text {:verbatim true}} {:slack_file {:id "F0CARD"}}] card-blocks))
      (is (=? [{:elements [{:elements [{} {} {:style {:bold true}}]}]}
               {}
               {:elements [{} {:border 0}]}
               {}
               {:elements [{:url string?, :style "primary"} {}]}]
              bug-blocks))
      (http-fake/with-fake-routes {#"^https://slack.com/api/chat\.postMessage.*"
                                   (fn [_] (mock-200-response (slurp "./test_resources/slack_post_chat_message_response.json")))}
        (mt/with-temporary-setting-values [slack-app-token "test-token"]
          (is (=? {:ok true}
                  (slack/post-chat-message! {:channel "C94712B6X", :blocks (into card-blocks bug-blocks)}))))))))

(deftest slack-token-error-test
  (notification.tu/with-send-notification-sync
    (mt/with-temporary-setting-values [slack-app-token    "test-token"
                                       admin-email        nil
                                       slack-token-valid? true]
      (mt/with-fake-inbox
        (http-fake/with-fake-routes {#"^https://slack.com/api/chat\.postMessage.*"
                                     (fn [_] (mock-200-response {:ok false, :error "account_inactive"}))}
          (testing "If a slack token is revoked, an email should be sent to admins, and the `slack-token-valid?` setting
                   should be set to false"
            (try
              (slack/post-chat-message! {:channel "C94712B6X" :text ":wow:"})
              (catch Throwable e
                (is (= :slack/invalid-token (:error-type (ex-data e))))
                (let [recipient->emails (mt/summarize-multipart-email #"Your Slack connection stopped working.")]
                  (is (=? {:from "notifications@metabase.com",
                           :subject "Your Slack connection stopped working",
                           :body [{"Your Slack connection stopped working." true}]}
                          (-> recipient->emails (get "crowberto@metabase.com") first)))
                  (is (= (t2/select-fn-set :email :model/User :is_superuser true)
                         (set (keys recipient->emails)))))
                (is (false? (channel.settings/slack-token-valid?))))))
          (testing "If `slack-token-valid?` is already false, no email should be sent"
            (mt/reset-inbox!)
            (try
              (slack/post-chat-message! {:channel "C94712B6X" :text ":wow:"})
              (catch Throwable e
                (is (= :slack/invalid-token (:error-type (ex-data e))))
                (is (= {} (mt/summarize-multipart-email #"Your Slack connection stopped working.")))))))
        (testing "No email is sent during token validation checks, even if `slack-token-valid?` is currently true"
          (mt/with-temporary-setting-values [slack-token-valid? true]
            (http-fake/with-fake-routes {conversations-endpoint (fn [_] (mock-200-response {:ok false, :error "account_inactive"}))}
              (mt/reset-inbox!)
              (is (= false (slack/valid-token? "abc")))
              (is (= {} (mt/summarize-multipart-email #"Your Slack connection stopped working.")))
              (is (channel.settings/slack-token-valid?)))))))))

(def auth-endpoint #"^https://slack\.com/api/auth\.test.*")

(deftest refresh-channels-and-usernames!-test
  (testing "Chooses correct value for :private-channels if groups:read scope is available"
    (are [oauth-scopes conversation-types]
         (let [request (atom nil)]
           (mt/with-temporary-setting-values [slack-app-token "test"]
             (http-fake/with-fake-routes
               {auth-endpoint
                (constantly
                 {:status 200
                  :body (json/encode {:ok true})
                  :headers {"x-oauth-scopes" oauth-scopes}})
                conversations-endpoint
                (fn [req]
                  (reset! request req)
                  {:status 200, :body (json/encode {:ok true})})
                users-endpoint
                (constantly {:status 200, :body (json/encode {:ok true})})}
               (slack/refresh-channels-and-usernames!)
               (let [{:keys [query-string]} @request
                     {:keys [types]}        (parse-query-string query-string)]
                 (= conversation-types types)))))

      ""            "public_channel"
      "groups:read" "public_channel,private_channel")))

(deftest refresh-channels-and-usernames!-users-read-scope-test
  (doseq [[scopes expected-types] [["channels:read,groups:read,chat:write" #{"channel"}]
                                   ["channels:read,groups:read,chat:write,users:read" #{"channel" "user"}]]]
    (testing (str "with scopes " scopes)
      (mt/with-temporary-setting-values [slack-app-token "test"]
        (http-fake/with-fake-routes
          {auth-endpoint
           (constantly
            {:status  200
             :body    (json/encode {:ok true})
             :headers {"x-oauth-scopes" scopes}})
           conversations-endpoint
           (comp mock-200-response mock-conversations-response-body)
           users-endpoint
           (if (str/includes? scopes "users:read")
             (comp mock-200-response mock-users-response-body)
             (constantly (mock-200-response {:ok false, :error "missing_scope", :needed "users:read"})))}
          (slack/clear-channel-cache!)
          (mt/with-log-messages-for-level [messages [metabase.channel.slack :info]]
            (slack/refresh-channels-and-usernames!)
            (is (= (not (contains? expected-types "user"))
                   (boolean (some #(str/includes? (:message %) "lacks the users:read scope") (messages))))))
          (is (= expected-types
                 (into #{} (map :type) (:channels (channel.settings/slack-cached-channels-and-usernames))))))))))
