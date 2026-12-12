(ns metabase.channel.email-test
  "Various helper functions for testing email functionality."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.audit-app.events.audit-log]
   [metabase.channel.email :as email]
   [metabase.channel.rest.api.email :as api.email]
   [metabase.channel.settings :as channel.settings]
   [metabase.config.core :as config]
   [metabase.notification.send :as notification.send]
   [metabase.premium-features.core :as premium-features]
   [metabase.premium-features.test-util :as premium-features.test-util]
   [metabase.test.data.users :as test.users]
   [metabase.test.util :as tu]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util :as u :refer [prog1]]
   [metabase.util.encryption :as encryption]
   [metabase.util.retry :as retry]
   [postal.core :as postal]
   [postal.message :as message]
   [throttle.core :as throttle])
  (:import
   (java.io File)
   (javax.activation MimeType)
   (javax.mail.internet MimeMessage)))

(set! *warn-on-reflection* true)

(comment metabase.audit-app.events.audit-log/keep-me)

;; TODO - this should be made dynamic so it's (at least theoretically) possible to use this in parallel
(def inbox
  "Map of email addresses -> sequence of messages they've received."
  (atom {}))

(defn reset-inbox!
  "Clear all messages from `inbox`."
  []
  (reset! inbox {}))

(defn- attachment-file
  "The file of `content` when it is a file that a send wrote to its attachment directory."
  ^File [content]
  (when (and (instance? java.net.URL content)
             (= "file" (.getProtocol ^java.net.URL content)))
    (let [file (io/file content)]
      (when (some-> file .getParentFile .getName (str/starts-with? "metabase_attachments_"))
        file))))

(defn keep-attachment-files
  "Return `email`, a channel message or a postal email, with each file in the attachment directory of a send replaced
  by a copy that outlives the send."
  [email]
  (letfn [(keep-part [part]
            (if-let [file (attachment-file (:content part))]
              (let [copy (doto (File/createTempFile "kept_attachment_" (str "_" (.getName file)))
                           .deleteOnExit)]
                (io/copy file copy)
                (assoc part :content (io/as-url copy)))
              part))
          (keep-parts [parts]
            (if (sequential? parts)
              (mapv #(cond-> % (map? %) keep-part) parts)
              parts))]
    (-> email
        (m/update-existing :message keep-parts)
        (m/update-existing :body keep-parts))))

(defn fake-inbox-email-fn
  "A function that can be used in place of `send-email!`.
   Put all messages into `inbox` instead of actually sending them."
  [_ email]
  (let [email (keep-attachment-files email)]
    (doseq [recipient (concat (:to email) (:bcc email))]
      ;; Read inside the swap, so a retry after another thread's write adds to the fresh list.
      (swap! inbox update recipient (fnil conj []) email))))

(defn do-with-expected-messages
  "Invokes `thunk`, blocking until `n` messages are found in the inbox."
  [n thunk]
  {:pre [(number? n)]}
  (let [p (promise)]
    ;; Watches get invoked on the callers thread. In our case, this will be the future (or background thread) that is
    ;; sending the message. It will block that thread, counting the number of messages. If it has reached it's goal,
    ;; it will deliver the promise
    (add-watch inbox ::inbox-watcher
               (fn [_key _ref _old-value new-value]
                 (let [num-msgs (count (apply concat (vals new-value)))]
                   (when (<= n num-msgs)
                     (deliver p num-msgs)))))
    (try
      (let [result        (thunk)
            ;; This will block the calling thread (i.e. the test) waiting for the promise to be delivered. There is a
            ;; very high timeout (30 seconds) that we should never reach, but without it, if we do hit that scenario, it
            ;; should at least not hang forever in CI
            promise-value (deref p (cond-> 30000 config/is-dev? (/ 10)) ::timeout)]
        (if (= promise-value ::timeout)
          (throw (Exception. "Timed out while waiting for messages in the inbox"))
          result))
      (finally
        (remove-watch inbox ::inbox-watcher)))))

(defn do-with-fake-inbox!
  "Impl for `with-fake-inbox` macro; prefer using that rather than calling this directly."
  [f]
  ;; `with-redefs`, not a dynamic redef: shared helper with ~84 call sites, some of which block in
  ;; `do-with-expected-messages` waiting on mail sent from other threads. Whether a dynamic redef reaches
  ;; those senders is unverified. `metabase.test` imports `inbox` from this ns, so converting it would
  ;; have to use the `dynamic-redefs/` alias, not `mt/`.
  #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
  (with-redefs [email/send-email! fake-inbox-email-fn]
    (reset-inbox!)
    (tu/with-temporary-setting-values [email-smtp-host "fake_smtp_host"
                                       email-smtp-port 587]
      (binding [notification.send/*default-options* (assoc notification.send/*default-options*
                                                           :notification/sync? true)]
        (f)))))

;;; TODO -- rename to `with-fake-inbox!` since it's not thread-safe.
(defmacro with-fake-inbox
  "Clear `inbox`, bind `send-email!` to `fake-inbox-email-fn`, set temporary settings for `email-smtp-username` and
  `email-smtp-password` (which will cause [[metabase.channel.settings/email-configured?]] to return `true`, and execute
  `body`.

   Fetch the emails send by dereffing `inbox`.

     (with-fake-inbox
       (send-some-emails!)
       @inbox)"
  [& body]
  {:style/indent 0}
  `(do-with-fake-inbox! (fn [] ~@body)))

(defmacro with-expected-messages
  "Invokes `body`, waiting until `n` messages are found in the inbox before returning. This is useful if the code you
  are testing sends emails via a future or background thread. Using this will block the test, waiting for the messages
  to arrive before continuing."
  [n & body]
  `(do-with-expected-messages ~n (fn [] ~@body)))

(defn- create-email-body->regex-fn
  "Returns a function expecting the email body structure. It will apply the regexes in `regex-seq` over the body and
  return map of the stringified regex as the key and a boolean as the value. True if it returns results via `re-find`
  false otherwise."
  [regex-seq]
  (fn [message-body]
    (let [{:keys [content]} message-body]
      (zipmap (map str regex-seq)
              (map #(boolean (re-find % content)) regex-seq)))))

(defn- regex-email-bodies*
  [regexes emails]
  (let [email-body->regex-boolean (create-email-body->regex-fn regexes)]
    (->> emails
         (m/map-vals (fn [emails-for-recipient]
                       (for [{:keys [body] :as email} emails-for-recipient
                             :let [matches (-> body first email-body->regex-boolean)]
                             :when (some true? (vals matches))]
                         (cond-> email
                           (:to email)  (update :to set)
                           (:bcc email) (update :bcc set)
                           true         (assoc :body matches)))))
         (m/filter-vals seq))))

(defn regex-email-bodies
  "Return messages in the fake inbox whose body matches the regex(es). The body will be replaced by a map with the
  stringified regex as it's key and a boolean indicated that the regex returned results."
  [& regexes]
  (regex-email-bodies* regexes @inbox))

(defn received-email-subject?
  "Indicate whether a user received an email whose subject matches the `regex`. First argument should be a keyword
  like :rasta, or an email address string."
  [user-or-email regex]
  (let [address (if (string? user-or-email) user-or-email (:username (test.users/user->credentials user-or-email)))
        emails  (get @inbox address)]
    (boolean (some #(re-find regex %) (map :subject emails)))))

(defn email-subjects
  [user-or-email]
  (let [address (if (string? user-or-email) user-or-email (:username (test.users/user->credentials user-or-email)))]
    (into #{} (map :subject) (get @inbox address))))

(defn received-email-body?
  "Indicate whether a user received an email whose body matches the `regex`. First argument should be a keyword
  like :rasta, or an email address string."
  [user-or-email regex]
  (let [address (if (string? user-or-email) user-or-email (:username (test.users/user->credentials user-or-email)))
        emails  (get @inbox address)]
    (boolean (some #(re-find regex %) (map #(if (string? (:body %))
                                              (:body %)
                                              (-> % :body first :content)) emails)))))

(deftest regex-email-bodies-test
  (letfn [(email [body] {:to #{"mail"}
                         :body [{:content body}]})
          (clean [emails] (m/map-vals #(map :body %) emails))]
    (testing "marks emails with regex match"
      (let [emails {"bob@metabase.com" [(email "foo bar baz")
                                        (email "other keyword")]
                    "sue@metabase.com" [(email "foo bar baz")]}]
        (is (= {"bob@metabase.com" [{"foo" true "keyword" false} {"foo" false "keyword" true}]
                "sue@metabase.com" [{"foo" true "keyword" false}]}
               (clean (regex-email-bodies* [#"foo" #"keyword"] emails))))))
    (testing "Returns only emails with at least one match"
      ;; drops the email that isn't matched by any regex
      (testing "Drops the email that doesn't match"
        (is (= {"bob@metabase.com" [{"foo" true "keyword" false}]}
               (clean (regex-email-bodies* [#"foo" #"keyword"]
                                           {"bob@metabase.com" [(email "foo")
                                                                (email "no-match")]})))))
      (testing "Drops the entry for the other person with no matching emails"
        (is (= {"bob@metabase.com" [{"foo" true "keyword" false}]}
               (clean (regex-email-bodies* [#"foo" #"keyword"]
                                           {"bob@metabase.com" [(email "foo")
                                                                (email "no-match")]
                                            "sue@metabase.com" [(email "no-match")]}))))
        (is (= {}
               (clean (regex-email-bodies* [#"foo" #"keyword"]
                                           {"bob@metabase.com" [(email "no-match")
                                                                (email "no-match")]
                                            "sue@metabase.com" [(email "no-match")]}))))))))

(defn- mime-type [mime-type-str]
  (-> mime-type-str
      MimeType.
      .getBaseType))

(defn- strip-timestamp
  "Remove the timestamp portion of attachment filenames.
  This is useful for creating stable filename keys in tests.
  For example, see `summarize-attachment` below.

  Eg. test_card_2024-03-05T22:30:24.077306Z.csv -> test_card.csv"
  [fname]
  (let [ext (last (str/split fname #"\."))
        name-parts (butlast (str/split fname #"_"))]
    (format "%s.%s" (str/join "_" name-parts) ext)))

(defn- summarize-attachment [email-attachment]
  (-> email-attachment
      (update :content-type mime-type)
      (update :content class)
      (update :content-id boolean)
      (u/update-if-exists :file-name strip-timestamp)))

(defn summarize-multipart-single-email
  [email & regexes]
  (let [email-body->regex-boolean (create-email-body->regex-fn regexes)
        body-or-content           (fn [email-body-seq]
                                    (doall
                                     (for [{email-type :type :as email-part} email-body-seq]
                                       (if (string? email-type)
                                         (email-body->regex-boolean email-part)
                                         (summarize-attachment email-part)))))]
    (cond-> email
      (:recipients email) (update :recipients set)
      (:to email)         (update :to set)
      (:bcc email)        (update :bcc set)
      (:message email)    (update :message body-or-content)
      (:body email)       (update :body body-or-content))))

(defn summarize-multipart-email
  "For text/html portions of an email, this is similar to `regex-email-bodies`, but for images in the attachments will
  summarize the contents for comparison in expects"
  [& regexes]
  (m/map-vals (fn [emails-for-recipient]
                (for [email emails-for-recipient]
                  (apply summarize-multipart-single-email email regexes)))
              @inbox))

(defn email-to
  "Creates a default email map for `user-or-user-kwd`, as would be returned by `with-fake-inbox`."
  ([user-or-user-kwd & [email-map]]
   (let [{:keys [email]} (if (keyword? user-or-user-kwd)
                           (test.users/fetch-user user-or-user-kwd)
                           user-or-user-kwd)
         to-type         (if (:bcc? email-map) :bcc :to)
         email-map       (dissoc email-map :bcc?)]
     {email [(merge {:from   (if-let [from-name (channel.settings/email-from-name)]
                               (str from-name " <" (channel.settings/email-from-address) ">")
                               (channel.settings/email-from-address))
                     to-type #{email}}
                    email-map)]})))

(defn temp-csv
  [file-basename content]
  (prog1 (File/createTempFile file-basename ".csv")
    (with-open [file (io/writer <>)]
      (.write ^java.io.Writer file ^String content))))

(defn mock-send-email!
  "To stub out email sending, instead returning the would-be email contents as a string"
  [_smtp-credentials email-details]
  (-> email-details
      message/make-jmessage
      message/message->str))

(deftest send-message!-test
  (tu/with-temporary-setting-values [email-from-address "lucky@metabase.com"
                                     email-from-name    "Lucky"
                                     email-smtp-host    "smtp.metabase.com"
                                     email-smtp-username "lucky"
                                     email-smtp-password "d1nner3scapee!"
                                     email-smtp-port     1025
                                     email-reply-to      ["reply-to-me@metabase.com" "reply-to-me-too@metabase.com"]
                                     email-smtp-security :none]
    (testing "basic sending"
      (is (=
           [{:from     "Lucky <lucky@metabase.com>"
             :to       ["test@test.com"]
             :subject  "101 Reasons to use Metabase"
             :reply-to (channel.settings/email-reply-to)
             :body     [{:type    "text/html; charset=utf-8"
                         :content "101. Metabase will make you a better person"}]}]
           (with-fake-inbox
             (email/send-message!
              :subject      "101 Reasons to use Metabase"
              :recipients   ["test@test.com"]
              :message-type :html
              :message      "101. Metabase will make you a better person")
             (@inbox "test@test.com")))))
    (testing "metrics collection"
      (tu/with-prometheus-system! [_ system]
        (with-fake-inbox
          (email/send-message!
           :subject      "101 Reasons to use Metabase"
           :recipients   ["test@test.com"]
           :message-type :html
           :message      "101. Metabase will make you a better person"))
        (is (= 1.0 (tu/metric-value system :metabase-email/messages)))
        (is (= 0.0 (tu/metric-value system :metabase-email/message-errors)))))
    (testing "error metrics collection"
      (tu/with-prometheus-system! [_ system]
        (binding [retry/*test-time-config-hook* #(assoc % :max-retries 0)]
          (dynamic-redefs/with-dynamic-fn-redefs [email/send-email! (fn [_ _] (throw (Exception. "test-exception")))]
            (email/send-message!
             :subject      "101 Reasons to use Metabase"
             :recipients   ["test@test.com"]
             :message-type :html
             :message      "101. Metabase will make you a better person")))
        (is (= 1.0 (tu/metric-value system :metabase-email/messages)))
        (is (= 1.0 (tu/metric-value system :metabase-email/message-errors)))))
    (testing "basic sending without email-from-name"
      (tu/with-temporary-setting-values [email-from-name nil]
        (is (=
             [{:from     (channel.settings/email-from-address)
               :to       ["test@test.com"]
               :subject  "101 Reasons to use Metabase"
               :reply-to (channel.settings/email-reply-to)
               :body     [{:type    "text/html; charset=utf-8"
                           :content "101. Metabase will make you a better person"}]}]
             (with-fake-inbox
               (email/send-message!
                :subject      "101 Reasons to use Metabase"
                :recipients   ["test@test.com"]
                :message-type :html
                :message      "101. Metabase will make you a better person")
               (@inbox "test@test.com"))))))
    (testing "with an attachment"
      (let [recipient    "csv_user@example.com"
            csv-contents "hugs_with_metabase,hugs_without_metabase\n1,0"
            csv-file     (temp-csv "metabase-reasons" csv-contents)
            params       {:subject      "101 Reasons to use Metabase"
                          :recipients   [recipient]
                          :message-type :attachments
                          :message      [{:type    "text/html; charset=utf-8"
                                          :content "100. Metabase will hug you when you're sad"}
                                         {:type         :attachment
                                          :content-type "text/csv"
                                          :file-name    "metabase-reasons.csv"
                                          :content      csv-file
                                          :description  "very scientific data"}]}]
        (testing "it sends successfully"
          (is (=
               [{:from     (str (channel.settings/email-from-name) " <" (channel.settings/email-from-address) ">")
                 :to       [recipient]
                 :subject  "101 Reasons to use Metabase"
                 :reply-to (channel.settings/email-reply-to)
                 :body     [{:type    "text/html; charset=utf-8"
                             :content "100. Metabase will hug you when you're sad"}
                            {:type         :attachment
                             :content-type "text/csv"
                             :file-name    "metabase-reasons.csv"
                             :content      csv-file
                             :description  "very scientific data"}]}]
               (with-fake-inbox
                 (m/mapply email/send-message! params)
                 (@inbox recipient)))))
        (testing "it does not wrap long, non-ASCII filenames"
          ;; Capture the rendered message via the `send-email!` redef rather than the return value of
          ;; `send-message!` — `send-message-or-throw!` sends each recipient batch for its side effect and does not
          ;; return the message.
          (let [sent (atom nil)]
            (dynamic-redefs/with-dynamic-fn-redefs [email/send-email! (fn [credentials email-details]
                                                                        (reset! sent (mock-send-email! credentials email-details)))]
              (let [basename                     "this-is-quite-long-and-has-non-Âſçïı-characters"
                    csv-file                     (temp-csv basename csv-contents)
                    params-with-problematic-file (-> params
                                                     (assoc-in [:message 1 :file-name] (str basename ".csv"))
                                                     (assoc-in [:message 1 :content] csv-file))]
                ;; Bad string (ignore the linebreak):
                ;; Content-Disposition: attachment; filename="=?UTF-8?Q?this-is-quite-long-and-ha?= =?UTF-8?Q?s-non-
                ;; =C3=82\"; filename*1=\"=C5=BF=C3=A7=C3=AF=C4=B1-characters.csv?="
                ;;           ^-- this is the problem
                ;; Acceptable string (again, ignore the linebreak):
                ;; Content-Disposition: attachment; filename= "=?UTF-8?Q?this-is-quite-long-and-ha?=
                ;; =?UTF-8?Q?s-non-=C3=82=C5=BF=C3=A7=C3=AF=C4=B1-characters.csv?="
                (m/mapply email/send-message! params-with-problematic-file)
                (is (re-find
                     #"(?s)Content-Disposition: attachment.+filename=.+this-is-quite-[\-\s?=0-9a-zA-Z]+-characters.csv"
                     @sent))))))))))

(deftest send-message!-cloud-test
  (premium-features.test-util/with-premium-features [:cloud-custom-smtp]
    (dynamic-redefs/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly true)]
      (tu/with-temporary-setting-values [email-from-address "standard@metabase.com"
                                         email-from-name "From Name"
                                         email-reply-to ["reply-to@metabase.com" "reply-to-me-too@metabase.com"]
                                         email-smtp-host-override "cloud.metabase.com"
                                         email-from-address-override "cloud@metabase.com"
                                         smtp-override-enabled true]
        (testing "Sends to cloud email settings when enabled"
          (is (=
               [{:from     "From Name <cloud@metabase.com>"
                 :to       ["test@test.com"]
                 :subject  "101 Reasons to use Metabase"
                 :reply-to ["reply-to@metabase.com" "reply-to-me-too@metabase.com"]
                 :body     [{:type    "text/html; charset=utf-8"
                             :content "101. Metabase will make you a better person"}]}]
               (with-fake-inbox
                 (email/send-message!
                  :subject "101 Reasons to use Metabase"
                  :recipients ["test@test.com"]
                  :message-type :html
                  :message "101. Metabase will make you a better person")
                 (@inbox "test@test.com")))))
        (testing "Sends to standard email settings when disabled, even if cloud settings are set"
          (tu/with-temporary-setting-values [smtp-override-enabled false]
            (is (=
                 [{:from     "From Name <standard@metabase.com>"
                   :to       ["test@test.com"]
                   :subject  "101 Reasons to use Metabase"
                   :reply-to ["reply-to@metabase.com" "reply-to-me-too@metabase.com"]
                   :body     [{:type    "text/html; charset=utf-8"
                               :content "101. Metabase will make you a better person"}]}]
                 (with-fake-inbox
                   (email/send-message!
                    :subject "101 Reasons to use Metabase"
                    :recipients ["test@test.com"]
                    :message-type :html
                    :message "101. Metabase will make you a better person")
                   (@inbox "test@test.com"))))))))))

(deftest send-message-or-throw!-smtp-host-test
  (premium-features.test-util/with-premium-features [:cloud-custom-smtp]
    (dynamic-redefs/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly true)]
      (let [sent-hosts (atom [])
            send!      #(email/send-message-or-throw! {:subject      "Subject"
                                                       :recipients   ["test@test.com"]
                                                       :message-type :text
                                                       :message      "Message"})]
        (dynamic-redefs/with-dynamic-fn-redefs [email/send-email! (fn [smtp-settings _] (swap! sent-hosts conj (:host smtp-settings)))]
          (tu/with-temporary-setting-values [email-smtp-host          nil
                                             email-smtp-host-override "cloud.metabase.com"
                                             smtp-override-enabled    true]
            (testing "sends through the custom SMTP server when it is the only one configured"
              (send!)
              (is (= ["cloud.metabase.com"] @sent-hosts)))
            (testing "sends nothing when the custom SMTP server is disabled and no primary host is set"
              (reset! sent-hosts [])
              (tu/with-temporary-setting-values [smtp-override-enabled false]
                (send!))
              (is (= [] @sent-hosts)))))))))

(deftest send-message-or-throw!-metrics-test
  (let [send! #(email/send-message-or-throw! {:subject      "Subject"
                                              :recipients   ["test@test.com"]
                                              :message-type :text
                                              :message      "Message"})]
    (tu/with-prometheus-system! [_ system]
      (testing "with no SMTP configured, a send attempt is skipped and neither email metric moves"
        (tu/with-temporary-setting-values [email-smtp-host nil]
          (is (false? (channel.settings/email-configured?)))
          (send!)
          (is (zero? (tu/metric-value system :metabase-email/messages)))
          (is (zero? (tu/metric-value system :metabase-email/message-errors)))))
      (testing "with SMTP configured, a failed send still counts as a message and an error"
        (tu/with-temporary-setting-values [email-smtp-host "fake_smtp_host"
                                           email-smtp-port 587]
          (is (channel.settings/email-configured?))
          (dynamic-redefs/with-dynamic-fn-redefs [email/send-email! (fn [_ _] (throw (ex-info "SMTP down" {})))]
            (is (thrown? Throwable (send!)))
            (is (= 1.0 (tu/metric-value system :metabase-email/messages)))
            (is (= 1.0 (tu/metric-value system :metabase-email/message-errors)))))))))

(deftest throttle-test
  ;; The throttle is applied once per logical message in send-message-or-throw!; check-email-throttle is the unit
  ;; that does the recipient accounting, so we exercise it directly (no actual sending involved).
  (let [throttle (fn [recipients] (email/check-email-throttle recipients) :ok)]
    (testing "throttle based on the number of recipients"
      (testing "with 3 separate emails"
        (with-redefs [email/email-throttler (#'email/make-email-throttler 3)]
          (testing "ok if there is no recipient"
            (is (= :ok (throttle {}))))
          (is (= :ok (throttle {:to ["1@metabase.com"]})))
          (is (= :ok (throttle {:bcc ["2@metabase.com"]})))
          (is (= :ok (throttle {:to ["3@metabase.com"]})))
          (is (thrown-with-msg?
               Exception
               #"Too many attempts!.*"
               (throttle {:to ["4@metabase.com"]})))
          (testing "still ok if there is no recipient"
            (is (= :ok (throttle {})))))
        (testing "with 1 small then 1 big event"
          (with-redefs [email/email-throttler (#'email/make-email-throttler 3)]
            (is (= :ok (throttle {:to ["1@metabase.com"]})))
            (is (= :ok (throttle {:bcc ["2@metabase.com"]
                                  :to ["3@metabase.com"]})))
            (is (thrown-with-msg?
                 Exception
                 #"Too many attempts!.*"
                 (throttle {:to ["4@metabase.com"]})))))))
    (testing "if an email has # of recipients greater than the limit"
      (testing "we skip throttle check if we haven't reached the limit"
        (with-redefs [email/email-throttler (#'email/make-email-throttler 3)]
          (is (= :ok (throttle {:to ["1@metabase.com"]})))
          ;; this one got through because we haven't reached the limit
          (is (= :ok (throttle {:to ["2@metabase.com" "3@metabase.com"]
                                :bcc ["4@metabase.com" "5@metabase.com"]})))
          (testing "senidng another will fail because we maxed-out the limit"
            (is (thrown-with-msg?
                 Exception
                 #"Too many attempts!.*"
                 (throttle {:to ["6@metabase.com"]}))))))
      (testing "still throttle if we already at limit"
        (with-redefs [email/email-throttler (#'email/make-email-throttler 3)]
          ;; max out the limit
          (is (= :ok (throttle {:to ["1@metabase.com" "2@metabase.com" "3@metabase.com"]})))
          (testing "but still max-out the limit"
            (is (thrown-with-msg?
                 Exception
                 #"Too many attempts!.*"
                 (throttle {:to ["4@metabase.com" "5@metabase.com" "6@metabase.com" "7@metabase.com"]})))))))
    (testing "keep retrying will eventually send the email"
      (with-redefs [email/email-throttler (throttle/make-throttler
                                           :email
                                           :attempt-ttl-ms     100
                                           :initial-delay-ms   100
                                           :attempts-threshold 3)]
        (is (= :ok (throttle {:to ["1@metabase.com" "2@metabase.com" "3@metabase.com"]})))
        (is (thrown-with-msg?
             Exception
             #"Too many attempts!.*"
             (throttle {:to ["4@metabase.com"]})))
        (is (some? (u/poll {:thunk       (fn [] (try (throttle {:to ["4@metabase.com"]})
                                                     (catch Exception _
                                                       nil)))
                            :done?       some?
                            :timeout-ms  200
                            :interval-ms 10})))))))

(deftest ^:parallel partition-recipients-test
  (let [recipients ["1@x.com" "2@x.com" "3@x.com" "4@x.com" "5@x.com"]]
    (testing "splits into consecutive batches of at most max-per-message, keeping the trailing short batch"
      (is (= [["1@x.com" "2@x.com"] ["3@x.com" "4@x.com"] ["5@x.com"]]
             (map vec (email/partition-recipients recipients 2)))))
    (testing "fewer recipients than the cap => a single batch"
      (is (= [recipients] (map vec (email/partition-recipients recipients 50)))))
    (testing "nil or non-positive max-per-message => no splitting"
      (is (= [recipients] (email/partition-recipients recipients nil)))
      (is (= [recipients] (email/partition-recipients recipients 0)))
      (is (= [recipients] (email/partition-recipients recipients -3))))
    (testing "empty recipients => no batch, so no message is produced"
      (is (= [] (email/partition-recipients [] 50)))
      (is (= [] (email/partition-recipients nil 50))))))

(deftest send-message-or-throw!-throttles-per-message-not-per-batch-test
  (testing "an over-limit message split into batches sends every batch exactly once without the throttle
            aborting mid-message (a mid-message throw makes the caller's retry resend already-sent batches,
            which is what duplicated the transform job-failure emails)"
    (let [sent (atom [])]
      ;; stub the actual network send, NOT send-email!, so the real throttle still runs
      (dynamic-redefs/with-dynamic-fn-redefs [postal/send-message (fn [& args]
                                                                    (let [m (last args)]
                                                                      (swap! sent conj (or (:to m) (:bcc m)))))]
        (with-redefs [email/email-throttler (#'email/make-email-throttler 3)]
          (tu/with-temporary-setting-values [email-smtp-host                  "fake_smtp_host"
                                             email-smtp-port                  587
                                             email-max-recipients-per-message 2]
            (let [recipients (mapv #(str % "@metabase.com") (range 5))]
              (is (nil? (email/send-message-or-throw! {:subject      "Job failed"
                                                       :recipients   recipients
                                                       :message-type :text
                                                       :message      "uh oh"
                                                       :bcc?         true}))
                  "the send completes without throwing even though 5 recipients > the limit of 3")
              (is (= 3 (count @sent)) "one message per batch")
              (is (= recipients (vec (mapcat identity @sent)))
                  "every recipient covered exactly once, in order — no batch dropped or duplicated"))))))))

(deftest send-message-or-throw!-splits-large-recipient-lists-test
  (let [sent (atom [])]
    (dynamic-redefs/with-dynamic-fn-redefs [email/send-email! (fn [_ email-details]
                                                                (swap! sent conj (or (:to email-details) (:bcc email-details))))]
      (tu/with-temporary-setting-values [email-smtp-host                   "fake_smtp_host"
                                         email-smtp-port                   587
                                         email-max-recipients-per-message  2]
        (let [recipients (mapv #(str % "@metabase.com") (range 5))]
          (testing "a 5-recipient email is split into 3 messages of at most 2 recipients each"
            (reset! sent [])
            (email/send-message-or-throw! {:subject "Job failed" :recipients recipients
                                           :message-type :text :message "uh oh" :bcc? true})
            (is (= 3 (count @sent)) "sends one message per batch")
            (is (every? #(<= (count %) 2) @sent) "no message exceeds the cap")
            (is (= recipients (vec (mapcat identity @sent))) "every recipient is covered exactly once, in order")))))
    (testing "with the cap unset, all recipients go in a single message (unchanged behavior)"
      (dynamic-redefs/with-dynamic-fn-redefs [email/send-email! (fn [_ email-details]
                                                                  (swap! sent conj (or (:to email-details) (:bcc email-details))))]
        (tu/with-temporary-setting-values [email-smtp-host                   "fake_smtp_host"
                                           email-smtp-port                   587
                                           email-max-recipients-per-message  nil]
          (reset! sent [])
          (email/send-message-or-throw! {:subject "Job failed" :recipients ["a@x.com" "b@x.com" "c@x.com"]
                                         :message-type :text :message "uh oh" :bcc? true})
          (is (= 1 (count @sent)))
          (is (= 3 (count (first @sent)))))))))

(def ^:private mb-to-smtp-override-settings
  {:email-smtp-host-override     :host
   :email-smtp-username-override :user
   :email-smtp-password-override :pass
   :email-smtp-port-override     :port
   :email-smtp-security-override :security})

(deftest humanize-error-messages-test
  (testing "host and port"
    (is (= {:errors {:email-smtp-host "Wrong host or port", :email-smtp-port "Wrong host or port"}}
           (#'email/humanize-error-messages @#'api.email/mb-to-smtp-settings
                                            {::email/error (Exception. "Couldn't connect to host, port: foobar, 789; timeout 1000: foobar")})))
    (is (= {:errors {:email-smtp-host-override "Wrong host or port", :email-smtp-port-override "Wrong host or port"}}
           (#'email/humanize-error-messages mb-to-smtp-override-settings
                                            {::email/error (Exception. "Couldn't connect to host, port: foobar, 789; timeout 1000: foobar")}))))
  (is (= {:message "Sorry, something went wrong. Please try again. Error: Some unexpected message"}
         (#'email/humanize-error-messages @#'api.email/mb-to-smtp-settings
                                          {::email/error (Exception. "Some unexpected message")})))
  (testing "Checks error classes for auth errors (#23918)"
    (let [exception (javax.mail.AuthenticationFailedException.
                     "" ;; Office365 returns auth exception with no message so we only saw "Read timed out" prior
                     (javax.mail.MessagingException.
                      "Exception reading response"
                      (java.net.SocketTimeoutException. "Read timed out")))]
      (is (= {:errors {:email-smtp-username "Wrong username or password"
                       :email-smtp-password "Wrong username or password"}}
             (#'email/humanize-error-messages @#'api.email/mb-to-smtp-settings {::email/error exception})))
      (is (= {:errors {:email-smtp-username-override "Wrong username or password"
                       :email-smtp-password-override "Wrong username or password"}}
             (#'email/humanize-error-messages mb-to-smtp-override-settings {::email/error exception}))))))

(defn- sent-jmessage!
  [message]
  (let [sent (atom nil)]
    (dynamic-redefs/with-dynamic-fn-redefs [postal/send-message (fn [_ email-details]
                                                                  (reset! sent email-details))]
      (tu/with-temporary-setting-values [email-smtp-host "fake_smtp_host"
                                         email-smtp-port 587]
        (email/send-message-or-throw! {:subject      "Inline image"
                                       :recipients   ["test@test.com"]
                                       :message-type :attachments
                                       :message      message})))
    (doto ^MimeMessage (message/make-jmessage @sent)
      (.saveChanges))))

(defn- content-base-type
  [^javax.mail.Part part]
  (.getBaseType (MimeType. (.getContentType part))))

(defn- mime-tree
  [^javax.mail.Part part]
  (let [content (.getContent part)]
    (if (instance? javax.mail.Multipart content)
      (into [(content-base-type part)]
            (map #(mime-tree (.getBodyPart ^javax.mail.Multipart content (int %))))
            (range (.getCount ^javax.mail.Multipart content)))
      (content-base-type part))))

(deftest send-message-with-inline-image-is-multipart-related-test
  (let [html  {:type    "text/html; charset=utf-8"
               :content "<img src=\"cid:chart\">"}
        image {:type         :inline
               :content-id   "chart"
               :content-type "image/png"
               :content      (temp-csv "inline-image" "not really a png")}
        csv   {:type         :attachment
               :content-type "text/csv"
               :file-name    "result.csv"
               :content      (temp-csv "result" "a,b")}]
    (doseq [[body expected] [[[html image]     ["multipart/related" "text/html" "image/png"]]
                             [[html image csv] ["multipart/mixed" ["multipart/related" "text/html" "image/png"] "text/csv"]]
                             [[html]           ["multipart/mixed" "text/html"]]
                             [[html csv]       ["multipart/mixed" "text/html" "text/csv"]]
                             [[csv]            ["multipart/mixed" "text/csv"]]]]
      (testing (mapv :type body)
        (is (= expected (mime-tree (sent-jmessage! body))))))))

(deftest smtp-settings-digest-password-test
  (letfn [(digest [secret-key]
            (with-redefs [encryption/default-secret-key secret-key]
              (email/smtp-settings-digest)))]
    (tu/with-temporary-setting-values [email-smtp-host     "smtp.example.com"
                                       email-smtp-port     587
                                       email-smtp-username "mailer@example.com"
                                       email-smtp-password nil]
      (let [secret-key (encryption/secret-key->hash "Orw0AAyzkO/kPTLJRxiyKoBHXa/d6ZcO+p+gpZO/wSQ=")]
        (testing "an env password is left out of the digest without an encryption key"
          (is (= (tu/with-temp-env-var-value! [mb-email-smtp-password "Summer2026!"] (digest nil))
                 (tu/with-temp-env-var-value! [mb-email-smtp-password "hunter2"] (digest nil)))))
        (testing "an env password is in the digest with an encryption key"
          (is (not= (tu/with-temp-env-var-value! [mb-email-smtp-password "Summer2026!"] (digest secret-key))
                    (tu/with-temp-env-var-value! [mb-email-smtp-password "hunter2"] (digest secret-key)))))
        (testing "a password saved in the app DB is in the digest without an encryption key"
          (is (not= (tu/with-temporary-setting-values [email-smtp-password "Summer2026!"] (digest nil))
                    (tu/with-temporary-setting-values [email-smtp-password "hunter2"] (digest nil)))))))))

(deftest check-smtp-connection-test
  (testing "throws without connecting when no SMTP host is set"
    (let [connected? (atom false)]
      (dynamic-redefs/with-dynamic-fn-redefs [email/smtp-connect (fn [& _] (reset! connected? true))]
        (tu/with-temporary-setting-values [email-smtp-host nil]
          (is (thrown-with-msg? Exception #"SMTP host is not set"
                                (email/check-smtp-connection)))))
      (is (false? @connected?))))
  (testing "connects with the settings that sending uses, and sends nothing"
    (let [connected (atom nil)
          sent?     (atom false)]
      (dynamic-redefs/with-dynamic-fn-redefs [email/smtp-connect (fn [settings & _] (reset! connected settings))
                                              email/send-email!   (fn [& _] (reset! sent? true))]
        (tu/with-temporary-setting-values [email-smtp-host     "smtp.example.com"
                                           email-smtp-port     587
                                           email-smtp-username "user"
                                           email-smtp-password "pass"
                                           email-smtp-security :starttls]
          (email/check-smtp-connection)))
      (is (=? {:host "smtp.example.com", :port 587, :user "user", :pass "pass", :starttls.required true}
              @connected))
      (is (false? @sent?))))
  (testing "throws when the server can't be reached"
    (tu/with-temporary-setting-values [email-smtp-host     "localhost"
                                       ;; nothing listens on port 1
                                       email-smtp-port     1
                                       email-smtp-security :none]
      (is (thrown? javax.mail.MessagingException
                   (email/check-smtp-connection))))))
