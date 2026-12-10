(ns metabase.channel.slack
  (:require
   [clj-http.client :as http]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.channel.settings :as channel.settings]
   [metabase.events.core :as events]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io IOException)))

(set! *warn-on-reflection* true)

(def ^:private slack-token-error-codes
  "List of error codes that indicate an invalid or revoked Slack token."
  ;; If any of these error codes are received from the Slack API, we send an email to all admins indicating that the
  ;; Slack integration is broken. In practice, the "account_inactive" error code is the one that is most likely to be
  ;; received. This would happen if access to the Slack workspace is manually revoked via the Slack UI.
  #{"invalid_auth", "account_inactive", "token_revoked", "token_expired"})

(def ^:private slack-rejected-error-codes
  "Error codes for a request that Slack will reject again on retry."
  ;; Each depends only on the request or the workspace setup, so a retry can't succeed (see the method docs on
  ;; docs.slack.dev).
  #{"not_in_channel" "missing_scope" "invalid_arguments" "invalid_channel" "posting_to_channel_denied"
    "file_type_not_allowed"})

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *send-token-error-emails?*
  "Whether to send an email to all admins when an invalid or revoked token error is received in response to a Slack
  API call. Should be set to false when checking if an unsaved token is valid. (Default: `true`)"
  true)

(defn- handle-error [body]
  (let [invalid-token?   (slack-token-error-codes (:error body))
        missing-channel? (= (:error body) "channel_not_found")
        rejected?        (slack-rejected-error-codes (:error body))
        message          (format "Slack API error: %s" (:error body))
        error-stub       {:error-code (:error body)
                          :error-type :slack/unknown}
        error            (cond
                           invalid-token?   (assoc error-stub :error-type :slack/invalid-token)
                           missing-channel? (assoc error-stub :error-type :slack/channel-not-found)
                           rejected?        (assoc error-stub :error-type :slack/rejected :response body)
                           :else            (assoc error-stub :response body))]
    (when (and invalid-token? *send-token-error-emails?*)
      ;; Check `slack-token-valid?` before sending emails to avoid sending repeat emails for the same invalid token.
      ;; We should send an email if `slack-token-valid?` is `true` or `nil` (i.e. a pre-existing bot integration is
      ;; being used)
      (when (channel.settings/slack-token-valid?)
        (events/publish-event! :event/slack-token-invalid {}))
      (channel.settings/slack-token-valid?! false))
    (when invalid-token?
      (log/warn (u/colorize :red (str "🔒 Your Slack authorization token is invalid or has been revoked. Please"
                                      " update your integration in Admin Settings -> Slack."))))
    (throw (ex-info message error))))

(defn- handle-response [{:keys [headers status body]}]
  (with-open [reader (io/reader body)]
    (let [body (json/decode+kw reader)]
      (if (and (= 200 status) (:ok body))
        (assoc body ::headers headers)
        (handle-error body)))))

(defn- do-slack-request [request-fn endpoint request]
  (let [token (or (get-in request [:query-params :token])
                  (get-in request [:form-params :token])
                  (channel.settings/unobfuscated-slack-app-token))]
    (when token
      (let [url     (str "https://slack.com/api/" (name endpoint))
            _       (log/tracef "Slack API request: %s" (pr-str url))
            request (m/deep-merge
                     {:headers        {:authorization (str "Bearer\n" token)}
                      :as             :stream
                      ;; use a relatively long connection timeout (10 seconds) in cases where we're fetching big
                      ;; amounts of data -- see #11735
                      :conn-timeout   10000
                      :socket-timeout 10000}
                     (m/dissoc-in request [:query-params :token]))]
        (try
          (handle-response (request-fn url request))
          (catch Throwable e
            (throw (ex-info (.getMessage e)
                            (cond-> (merge (ex-data e) {:url url})
                              (= 429 (:status (ex-data e))) (assoc :error-type :slack/rate-limited))
                            e))))))))

(defn GET
  "Make a GET request to the Slack API."
  [endpoint & {:as query-params}]
  (do-slack-request http/get endpoint {:query-params query-params}))

(defn- POST
  "Make a POST request to the Slack API."
  [endpoint body]
  (do-slack-request http/post endpoint body))

(defn- oauth-scopes
  "Returns the set of scopes associated with the current token"
  []
  (let [{::keys [headers]} (GET "auth.test")
        {:strs [x-oauth-scopes]} headers]
    (set (str/split x-oauth-scopes #","))))

(defn- next-cursor
  "Get a cursor for the next page of results in a Slack API response, if one exists."
  [response]
  (not-empty (get-in response [:response_metadata :next_cursor])))

(def ^:private max-list-results
  "Absolute maximum number of results to fetch from Slack API list endpoints. To prevent unbounded pagination of
  results. Don't set this too low -- some orgs have many thousands of channels (see #12978)"
  10000)

(defn- paged-list-request
  "Make a GET request to a Slack API list `endpoint`, returning a sequence of objects returned by the top level
  `results-key` in the response. If additional pages of results exist, fetches those lazily, up to a total of
  `max-list-results`."
  [endpoint response->data params]
  ;; use default limit (page size) of 1000 instead of 100 so we don't end up making a hundred API requests for orgs
  ;; with a huge number of channels or users.
  (let [default-params {:limit 1000}
        response       (m/mapply GET endpoint (merge default-params params))
        data           (response->data response)]
    (when (seq response)
      (take
       max-list-results
       (concat
        data
        (when-let [next-cursor (next-cursor response)]
          (lazy-seq
           (paged-list-request endpoint response->data (assoc params :cursor next-cursor)))))))))

(defn channel-transform
  "Transformation from slack's api representation of a channel to our own."
  [channel]
  {:display-name (str \# (:name channel))
   :name         (:name channel)
   :id           (:id channel)
   :type         "channel"})

(defn conversations-list
  "Calls Slack API `conversations.list` and returns list of available 'conversations' (channels and direct messages).
  By default only fetches channels, and returns them with their # prefix. Note the call to [[paged-list-request]] will
  only fetch the first [[max-list-results]] items.

  Pass :private-channels true to request private channels (requires the groups:read oauth-scope)."
  [& {:keys [private-channels query-parameters]}]
  (let [types  (if private-channels
                 "public_channel,private_channel"
                 "public_channel")
        params (merge {:exclude_archived true, :types types} query-parameters)]
    (paged-list-request "conversations.list"
                        ;; response -> channel names
                        #(->> % :channels (map channel-transform))
                        params)))

(defn channel-exists?
  "Returns a Boolean indicating whether a channel with a given name exists in the cache."
  [channel-name]
  (boolean
   (let [channel-names (into #{} (comp (map (juxt :name :id))
                                       cat)
                             (:channels (channel.settings/slack-cached-channels-and-usernames)))]
     (and channel-name (contains? channel-names channel-name)))))

(defn auth-test
  "Calls Slack API `auth.test` with the saved token, and returns nil when no token is saved. Throws when Slack rejects
  the token, without marking it invalid or emailing the admins."
  []
  (binding [*send-token-error-emails?* false]
    (GET "auth.test")))

(mu/defn valid-token?
  "Check whether a Slack token is valid by checking if the `conversations.list` Slack api accepts it."
  [token :- ms/NonBlankString]
  (try
    (binding [*send-token-error-emails?* false]
      (boolean (take 1 (:channels (GET "conversations.list" :limit 1, :token token)))))
    (catch Throwable e
      (if (slack-token-error-codes (:error-code (ex-data e)))
        false
        (throw e)))))

(defn user-transform
  "Transformation from slack api user to our own internal representation."
  [member]
  {:display-name (str \@ (:name member))
   :type         "user"
   :name         (:name member)
   :id           (:id member)})

(defn- users-seq
  "The people among the `users.list` `members`, transformed with [[user-transform]]. Lazy, one member at a time."
  [members]
  (->> members
       (remove :deleted)
       (remove :is_bot)
       (map user-transform)))

(defn users-list
  "Calls Slack API `users.list` endpoint and returns the list of available users with their @ prefix. Note the call
  to [[paged-list-request]] will only fetch the first [[max-list-results]] items."
  [& {:as query-parameters}]
  (users-seq (paged-list-request "users.list" :members query-parameters)))

(def ^:private lookups
  "Results of looking up names missing from the cache: the normalized name with its prefix (`\"#europe\"`, `\"@bob\"`)
  -> `{:id id-or-nil, :at instant}`, where a nil `:id` means the name wasn't found."
  (system/mutable-component-handle ::lookups (constantly {})))

(defonce ^:private refresh-lock (Object.))

(defn- needs-refresh? []
  (u.date/older-than?
   (channel.settings/slack-channels-and-usernames-last-updated)
   (t/minutes 10)))

(defn clear-channel-cache!
  "Clear the Slack channels cache, and reset its last-updated timestamp to its default value (the Unix epoch). Also
  forget the results of looking up names missing from the cache."
  []
  (channel.settings/slack-channels-and-usernames-last-updated! channel.settings/zoned-time-epoch)
  (channel.settings/slack-cached-channels-and-usernames! {:channels []})
  (mc/reset! lookups {}))

(defn refresh-channels-and-usernames!
  "Refreshes users and conversations in slack-cache. finds both in parallel, sets
  [[slack-cached-channels-and-usernames]], and resets the [[slack-channels-and-usernames-last-updated]] time."
  []
  (when (channel.settings/slack-configured?)
    (log/info "Refreshing slack channels and usernames.")
    (let [scopes        (oauth-scopes)
          users         (future (if (contains? scopes "users:read")
                                  (vec (users-list))
                                  (do (log/info "Skipping Slack users: the token lacks the users:read scope.")
                                      [])))
          conversations (future (vec (conversations-list :private-channels (contains? scopes "groups:read"))))]
      (channel.settings/slack-cached-channels-and-usernames! {:channels (concat @conversations @users)})
      (channel.settings/slack-channels-and-usernames-last-updated! (t/zoned-date-time)))))

(defn refresh-channels-and-usernames-when-needed!
  "Refreshes users and conversations in slack-cache on a per-instance lock."
  []
  (when (needs-refresh?)
    (locking refresh-lock
      (when (needs-refresh?)
        (refresh-channels-and-usernames!)))))

(defn bug-report-channel
  "Looks in [[slack-cached-channels-and-usernames]] to check whether a channel exists with the expected name from the
  [[slack-bug-report-channel]] setting with an # prefix. If it does, returns the channel details as a map. If it doesn't,
  throws an error that advises an admin to create it."
  []
  (let [channel-name (channel.settings/slack-bug-report-channel)]
    (if (channel-exists? channel-name)
      channel-name
      (let [message (str (tru "Slack channel named `{0}` is missing!" channel-name)
                         " "
                         (tru "Please create or unarchive the channel in order to complete the Slack integration.")
                         " "
                         (tru "The channel is used for storing bug reports."))]
        (log/error (u/format-color 'red message))
        (throw (ex-info message {:status-code 400}))))))

(def ^:private NonEmptyByteArray
  [:and
   (ms/InstanceOfClass (Class/forName "[B"))
   [:fn not-empty]])

(defn complete!
  "Completes the file upload by calling the `files.completeUploadExternal` endpoint, and polls the same endpoint until
   the file is uploaded. Returns the URL of the uploaded file. Shares into a channel via `channel-id`, or with a user
   via `user-id` — `channel_id` rejects user IDs, while `channels` takes them and opens the DM itself."
  [& {:keys [file-id filename channel-id user-id initial-comment]}]
  (let [complete! (fn []
                    (POST "files.completeUploadExternal"
                      {:query-params (cond-> {:files (json/encode [{:id file-id, :title filename}])}
                                       channel-id      (assoc :channel_id channel-id)
                                       user-id         (assoc :channels user-id)
                                       initial-comment (assoc :initial_comment initial-comment))}))
        complete-response
        (try
          (complete!)
          (catch Throwable e
            (throw (ex-info (ex-message e) (assoc (ex-data e) :filename filename)))))
        uploaded? (fn [complete-response] (seq (get-in complete-response [:files 0 :filetype])))
        _ (when-not (or (uploaded? complete-response)
                        (u/poll {:thunk complete!
                                 :done? uploaded?
                                 ;; Cal 2024-04-30: this typically takes 1-2 seconds to succeed.
                                 ;; If it takes more than 20 seconds, something else is wrong and we should abort.
                                 :timeout-ms 20000
                                 :interval-ms 500}))
            (throw (ex-info "Timed out waiting to confirm the file was uploaded to Slack."
                            {:filename filename})))]
    (get-in complete-response [:files 0 :url_private])))

(defn- get-upload-url! [filename file]
  (POST "files.getUploadURLExternal" {:query-params {:filename filename
                                                     :length   (count file)}}))

(defn- upload-file-to-url! [upload-url file]
  (let [response (http/post upload-url {:multipart [{:name "file", :content file}]})]
    (if (= (:status response) 200)
      response
      (throw (ex-info "Failed to upload file to Slack:" (select-keys response [:status :body]))))))

(mu/defn upload-file!
  "Calls Slack API `files.getUploadURLExternal` and `files.completeUploadExternal` endpoints to upload a file and returns
   the URL of the uploaded file."
  [file       :- NonEmptyByteArray
   filename   :- ms/NonBlankString]
  {:pre [(channel.settings/slack-configured?)]}
  ;; TODO: we could make uploading files a lot faster by uploading the files in parallel.
  ;; Steps 1 and 2 can be done for all files in parallel, and step 3 can be done once at the end.
  (let [;; Step 1: Get the upload URL using files.getUploadURLExternal
        {:keys [upload_url file_id]} (get-upload-url! filename file)
        ;; Step 2: Upload the file to the obtained upload URL
        _ (upload-file-to-url! upload_url file)
        ;; Step 3: Complete the upload using files.completeUploadExternal
        file-url (complete! {:file-id    file_id
                             :filename   filename})]
    (u/prog1 {:url file-url
              :id file_id}
      (log/debug "Uploaded image" (:url <>)))))

(def ^:private slack-temporary-error-codes
  "Error codes for a request that Slack may accept on retry."
  #{"ratelimited" "internal_error" "fatal_error" "service_unavailable" "request_timeout"})

(defn- temporary-failure?
  "Whether `e`, thrown by a Slack call, is an HTTP 429 or 5xx, a network I/O failure (such as a timeout or a refused
  connection), or a temporary Slack error code."
  [e]
  (let [{:keys [status error-code]} (ex-data e)]
    (boolean
     (or (and (int? status) (or (= 429 status) (<= 500 status 599)))
         (slack-temporary-error-codes error-code)
         (instance? IOException (ex-cause e))))))

(defn- join-channel!
  "Best-effort: have the bot join `channel-id`. Sharing a file into a channel requires membership (Slack returns
  `not_in_channel` otherwise); posting messages does not, since that uses `chat:write.public`. Joining only works for
  public channels — private channels need the bot invited, so a failure here is logged and ignored. A temporary
  failure is rethrown, so the send retries and joins again."
  [channel-id]
  (try
    (POST "conversations.join" {:query-params {:channel channel-id}})
    (catch Throwable e
      (when (temporary-failure? e)
        (throw e))
      (log/warnf "Could not join Slack channel %s; a file share may fail: %s" channel-id (ex-message e)))))

(def ^:private slack-user-id-pattern
  "Slack user IDs start with U (people) or W (Enterprise Grid). They are rejected by `files.completeUploadExternal`'s
  `channel_id`, so a file shared with a user goes through its `channels` parameter instead."
  #"^[UW][A-Z0-9]{8,}$")

(defn- complete-upload!
  "Get an upload URL from Slack, push the `file` bytes to it, and complete the upload with one
  `files.completeUploadExternal` call — sharing it as described by `share` (`{:channel-id …}` or `{:user-id …}`), with
  `initial-comment` as the message text when provided. Slack's docs say that method can only be called once, so its
  reply is not polled."
  [file filename {:keys [channel-id user-id]} initial-comment]
  (let [{:keys [upload_url file_id]} (get-upload-url! filename file)]
    (upload-file-to-url! upload_url file)
    (try
      (POST "files.completeUploadExternal"
        {:query-params (cond-> {:files (json/encode [{:id file_id, :title filename}])}
                         channel-id      (assoc :channel_id channel-id)
                         user-id         (assoc :channels user-id)
                         initial-comment (assoc :initial_comment initial-comment))})
      (catch Throwable e
        (throw (ex-info (ex-message e) (assoc (ex-data e) :filename filename) e))))
    nil))

(def ^:private lookup-ttl
  "How long a lookup result is remembered: the same window as [[needs-refresh?]]."
  (t/minutes 10))

(defn- prefixed-name
  "For a `#channel` or `@user` value, the cache entry type, the name and the memory key. A `#` name is trimmed and
  lowercased, as Slack channel names are lowercase; an `@` name is only trimmed. Nil for a value with no prefix."
  [value]
  (when-let [type ({\# "channel", \@ "user"} (first value))]
    (let [name (cond-> (str/trim (subs value 1))
                 (= type "channel") u/lower-case-en)]
      {:type type, :name name, :key (str (first value) name)})))

(defn- find-cached-by-type
  "The ID of the cached entry of `type` (\"channel\" or \"user\") named `name`, if any."
  [type name]
  (some #(when (and (= type (:type %)) (= name (:name %))) (:id %))
        (:channels (channel.settings/slack-cached-channels-and-usernames))))

(defn- find-id
  "Page through Slack's channels (`type` \"channel\") or users (\"user\") and return the ID of the first one named
  `name`, or nil. Reads no page past the match. Private channels are included when the token has `groups:read`;
  users need `users:read`. An HTTP 429 anywhere in the lookup throws `:slack/lookup-rate-limited`."
  [type name]
  (try
    (let [scopes  (oauth-scopes)
          entries (if (= type "channel")
                    (map channel-transform
                         (paged-list-request "conversations.list"
                                             :channels
                                             {:exclude_archived true
                                              :types            (if (contains? scopes "groups:read")
                                                                  "public_channel,private_channel"
                                                                  "public_channel")}))
                    (if (contains? scopes "users:read")
                      (users-seq (paged-list-request "users.list" :members {}))
                      (throw (ex-info (format "Can't look up Slack user @%s without the users:read scope." name)
                                      {:error-type :slack/channel-not-found}))))]
      (some #(when (= name (:name %)) (:id %)) entries))
    (catch clojure.lang.ExceptionInfo e
      (if (= 429 (:status (ex-data e)))
        (throw (ex-info (format "Slack rate-limited the lookup of %s" name)
                        (assoc (ex-data e) :error-type :slack/lookup-rate-limited)
                        e))
        (throw e)))))

(defn- remembered-find-id
  "[[find-id]], remembering each result, found or not, for [[lookup-ttl]] under `key`. A lookup that throws is not
  remembered. Throws `:slack/channel-not-found` when there is no match."
  [{:keys [type name key]}]
  (let [now      (t/instant)
        expired? (fn [{:keys [at]}] (t/before? at (t/minus now lookup-ttl)))
        entry    (get @lookups key)
        id       (if (and entry (not (expired? entry)))
                   (:id entry)
                   (let [id (find-id type name)]
                     (mc/swap! lookups #(assoc (m/remove-vals expired? %) key {:id id, :at now}))
                     id))]
    (or id
        (throw (ex-info (format "Slack %s not found: %s" type key)
                        {:error-type :slack/channel-not-found})))))

(defn- resolve-recipient
  "The ID to share a file with for `value`. A `#channel` or `@user` name is searched in the cache by type, then looked
  up in Slack. Any other value is searched in the cache by name or ID, and otherwise used as it is."
  [value]
  (if-let [prefixed (prefixed-name value)]
    (if (str/blank? (:name prefixed))
      (throw (ex-info (format "Slack %s name is empty: %s" (:type prefixed) value)
                      {:error-type :slack/channel-not-found}))
      (or (find-cached-by-type (:type prefixed) (:name prefixed))
          (remembered-find-id prefixed)))
    (or (:id (channel.settings/find-cached-slack-channel-or-username value)) value)))

(mu/defn upload-file-to-channel!
  "Upload `file` bytes to Slack and share them as a downloadable file. `channel-id` may be a channel ID, a user ID, or
  a legacy display name (\"#general\"/\"@bob\"), which is resolved through the cached channel/user list, or looked up
  in Slack when it isn't cached. Either way the file arrives as one message with `initial-comment` (mrkdwn, optional)
  as its caption. A channel is joined first, since sharing into one requires membership; a user's DM is opened by
  Slack itself. Throws when the name can't be resolved or the share fails."
  ([file       :- NonEmptyByteArray
    filename   :- ms/NonBlankString
    channel-id :- ms/NonBlankString]
   (upload-file-to-channel! file filename channel-id nil))
  ([file            :- NonEmptyByteArray
    filename        :- ms/NonBlankString
    channel-id      :- ms/NonBlankString
    initial-comment :- [:maybe :string]]
   {:pre [(channel.settings/slack-configured?)]}
   (let [target (resolve-recipient channel-id)]
     (if (re-matches slack-user-id-pattern target)
       (complete-upload! file filename {:user-id target} initial-comment)
       (do
         (join-channel! target)
         (complete-upload! file filename {:channel-id target} initial-comment))))))

(mr/def ::slack-block
  "A Slack Block Kit block or legacy `attachments` entry, whose keys are Slack's (see https://api.slack.com/block-kit)."
  [:map {:closed false, :description "Slack Block Kit block"}])

(mu/defn post-chat-message!
  "Calls Slack API `chat.postMessage` endpoint and posts a message to a channel.
  message-blocks if provided should be a map containing slack message blocks
  e.g [{:type \"section\", :text {:type \"plain_text\", :text \"Hello, world!\"}}]
  See: https://app.slack.com/block-kit-builder"
  [message-content :- [:map {:closed true}
                       [:channel                      :string]
                       [:blocks      {:optional true} [:sequential ::slack-block]]
                       [:text        {:optional true} :string]
                       [:attachments {:optional true} [:sequential ::slack-block]]]]
  ;; TODO: it would be nice to have an emoji or icon image to use here
  (let [base-params    {:username "Metabot"
                        :icon_url "http://static.metabase.com/metabot_slack_avatar_whitebg.png"}
        message-params (update-vals message-content #(if (string? %) % (json/encode %)))]
    ;; https://api.slack.com/methods/chat.postMessage
    (POST "chat.postMessage"
      {:form-params (merge base-params message-params)})))
