(ns metabase.channel.slack-test
  (:require
   [clj-http.fake :as http-fake]
   [clojure.set :as s]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.channel.core :as channel]
   [metabase.channel.impl.slack :as channel.impl.slack]
   [metabase.channel.render.core :as channel.render]
   [metabase.channel.rest.api.slack :as channel.api.slack]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as slack]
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
      (mt/with-temporary-setting-values [slack-app-token "test-token"]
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
          (is (= "https://files.slack.com/files-pri/DDDDDDDDD-EEEEEEEEE/wow.gif"
                 (slack/upload-file-to-channel! file-bytes filename "C0CHANNEL" "*Aviary KPIs*")))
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
          (is (= "https://files.slack.com/files-pri/DDDDDDDDD-EEEEEEEEE/wow.gif"
                 (slack/upload-file-to-channel! file-bytes filename "U0USER123" "*Aviary KPIs*")))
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

(defn- slack-id? [s]
  (boolean (re-matches #"[A-Z][A-Z0-9]{8,}" (str s))))

(defn- name-only-slack-routes
  "Fake Slack API routes that record each call in `calls`, take a channel name only in `chat.postMessage`, which
  answers with the ID `C0PRIVATE1`, and answer a file share into an ID with `share-response`."
  [calls share-response]
  (let [upload-url "https://files.slack.com/upload/v1/CwABAAAAWgoAAZnBg"]
    {#"^https://slack.com/api/chat\.postMessage.*"
     (fn [req]
       (swap! calls conj [:post (select-keys (parse-query-string (slurp (:body req))) [:channel :text])])
       (mock-200-response {:ok true :channel "C0PRIVATE1" :ts "1700000000.000100"}))

     #"^https://slack.com/api/conversations\.join.*"
     (fn [req]
       (let [channel (:channel (parse-query-string (:query-string req)))]
         (swap! calls conj [:join channel])
         (mock-200-response (if (slack-id? channel)
                              (slurp "./test_resources/slack_conversations_join_response.json")
                              {:ok false :error "channel_not_found"}))))

     #"^https://slack.com/api/files\.getUploadURLExternal.*"
     (fn [_] (mock-200-response {:ok true :upload_url upload-url :file_id "DDDDDDDDD-EEEEEEEEE"}))

     upload-url
     (fn [_] (mock-200-response "OK"))

     #"^https://slack.com/api/files\.completeUploadExternal.*"
     (fn [req]
       (let [params (parse-query-string (:query-string req))]
         (swap! calls conj [:share (select-keys params [:channel_id :initial_comment])])
         (mock-200-response (if (slack-id? (:channel_id params))
                              share-response
                              {:ok false :error "invalid_arguments"}))))}))

(deftest pdf-reaches-uncached-channel-name-test
  (let [pdf                {:bytes (.getBytes "fake-pdf") :filename "dashboard.pdf" :comment "*Aviary KPIs*"}
        send-pdf!          (fn [share-response]
                             (let [calls (atom [])]
                               (http-fake/with-fake-routes (name-only-slack-routes calls share-response)
                                 (mt/with-temporary-setting-values [slack-app-token                     "test-token"
                                                                    slack-cached-channels-and-usernames {:channels []}]
                                   (channel/send! {:type :channel/slack}
                                                  {:channel "#private-reports" :blocks [] :pdf pdf})))
                               @calls))
        caption-then-share [[:post {:channel "#private-reports" :text "*Aviary KPIs*"}]
                            [:join "C0PRIVATE1"]
                            [:share {:channel_id "C0PRIVATE1"}]]]
    (testing "a channel name missing from the cache gets the caption, then the PDF in the ID chat.postMessage returns"
      (is (= caption-then-share
             (send-pdf! (slurp "./test_resources/slack_upload_file_response.json")))))
    (testing "when sharing into that channel fails, the caption already posted is not posted again"
      (is (= caption-then-share
             (send-pdf! {:ok false :error "not_in_channel"}))))))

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
