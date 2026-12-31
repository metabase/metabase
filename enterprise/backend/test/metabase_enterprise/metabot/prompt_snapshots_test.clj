(ns metabase-enterprise.metabot.prompt-snapshots-test
  "The texts a Metabot turn stores in `metabot_prompt_snapshot`, and the proof that they are enough: each replay test
  runs a turn through the web chat endpoint against a stubbed LLM, captures the system prompt and the tools the LLM
  call gets, and compares them with what [[prompt-snapshots/turn-prompt]] reads back from the app database alone."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   ;; Loaded here so that the EE implementation is registered before [[do-with-oss-prompt-snapshots!]] copies the
   ;; registry. Without it, a turn inside that helper loads the namespace, and the helper then restores a registry
   ;; that has no EE implementation.
   [metabase-enterprise.metabot.prompt-snapshots]
   [metabase.app-db.encryption :as mdb.encryption]
   [metabase.llm.test-util :as llm.tu]
   [metabase.metabot.agent.prompt-fingerprint :as prompt-fingerprint]
   [metabase.metabot.conversation-title :as conversation-title]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.models.metabot-prompt-snapshot :as metabot-prompt-snapshot]
   [metabase.metabot.prompt-snapshots :as prompt-snapshots]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self :as metabot.self]
   [metabase.metabot.test-util :as mut]
   [metabase.premium-features.defenterprise :as defenterprise]
   [metabase.search.entity-retrieval.core :as entity-retrieval]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.encryption :as encryption]
   [metabase.util.encryption-test :as encryption-test]
   [metabase.util.log.capture :as log.capture]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(def ^:private test-provider "openrouter/anthropic/claude-haiku-4-5")

(def ^:private placeholder prompt-fingerprint/custom-instructions-placeholder)

(defn- do-with-turns!
  "Call `f` with a function that runs one web chat turn against a stubbed LLM. The function takes `:profile-id`,
  `:context`, `:headers` and `:permissions`, the user's Metabot permissions, and returns `:request`, the system
  prompt and the canonical tool JSON that the turn's LLM call got, and `:message`, the stored assistant row.

  The snapshot table is empty at the start, and what the turns store is deleted at the end."
  [f]
  (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                     llm-metabot-provider test-provider]
    (mt/with-model-cleanup [:model/MetabotMessage
                            [:model/MetabotConversation :created_at]
                            :model/MetabotPromptSnapshot]
      (t2/delete! :model/MetabotPromptSnapshot)
      (f (fn turn!
           ([] (turn! {}))
           ([{:keys [profile-id context headers permissions]}]
            (let [requests        (atom [])
                  conversation-id (str (random-uuid))]
              (binding [scope/*current-user-metabot-permissions* (or permissions scope/all-yes-permissions)]
                (mt/with-dynamic-fn-redefs [metabot.self/call-llm
                                            (fn [_model system _parts tools _tracking _opts]
                                              (swap! requests conj
                                                     {:system system
                                                      :tools  (prompt-fingerprint/canonical-tools-json (vals tools))})
                                              (mut/mock-llm-response [{:type :start :id "msg-1"}
                                                                      {:type :text :text "Done"}]))
                                            conversation-title/ensure-title! (constantly {:status :missing})
                                            conversation-title/submit!       (constantly nil)]
                  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                        {:request-options {:headers (or headers {})}}
                                        (cond-> {:message         "hello"
                                                 :context         (or context {})
                                                 :conversation_id conversation-id
                                                 :state           {}}
                                          profile-id (assoc :profile_id profile-id)))))
              {:request (first @requests)
               :message (t2/select-one :model/MetabotMessage :conversation_id conversation-id :role :assistant)})))))))

(defn- snapshots
  "Every stored snapshot, read through the model, so that `encrypted_content` is plain text."
  []
  (t2/select :model/MetabotPromptSnapshot {:order-by [[:id :asc]]}))

(defn- kinds [] (frequencies (map :kind (snapshots))))

(defn- plain-text [{:keys [content encrypted_content]}] (or content encrypted_content))

(defmacro ^:private with-chat-instructions
  "Run `body` with `text` as the custom instructions of the chat experience."
  [text & body]
  `(mt/with-premium-features #{:ai-controls}
     (mt/with-temporary-setting-values [~'metabot-chat-system-prompt ~text]
       ~@body)))

;;; ------------------------------------------------ The model ------------------------------------------------

(defn- row [kind column text]
  {:kind kind :hash (prompt-fingerprint/sha256-hex text) column text :created_at (java.time.OffsetDateTime/now)})

(deftest one-content-column-by-kind-test
  (mt/with-model-cleanup [:model/MetabotPromptSnapshot]
    (testing "each kind stores its text in its own column"
      (is (=? [{:kind "system_prompt" :content "a prompt" :encrypted_content nil}]
              (metabot-prompt-snapshot/create-metabot-prompt-snapshots!
               [(row "system_prompt" :content "a prompt")])))
      (is (=? [{:kind "custom_instructions" :content nil :encrypted_content "be brief"}]
              (metabot-prompt-snapshot/create-metabot-prompt-snapshots!
               [(row "custom_instructions" :encrypted_content "be brief")]))))
    (testing "a write with the text in the other column fails, and stores nothing"
      (doseq [bad [(row "custom_instructions" :content "plain instructions")
                   (row "system_prompt" :encrypted_content "encrypted prompt")
                   (row "tools" :encrypted_content "[]")
                   (assoc (row "tools" :content "[1]") :encrypted_content "[1]")
                   (dissoc (row "tools" :content "[2]") :content)]]
        (is (thrown-with-msg? Exception #"exactly one column"
                              (metabot-prompt-snapshot/create-metabot-prompt-snapshots! [bad])))
        (is (not (metabot.db/prompt-snapshot-exists? (:kind bad) (:hash bad))))))
    (testing "a second row with the same kind and hash is refused"
      (is (thrown? Exception
                   (metabot-prompt-snapshot/create-metabot-prompt-snapshots!
                    [(row "system_prompt" :content "a prompt")]))))))

(deftest custom-instructions-are-encrypted-at-rest-test
  (let [text    "Never mention the Q3 reorganization."
        k1      "Orw0AAyzkO/kPTLJRxiyKoBHXa/d6ZcO+p+gpZO/wSQ="
        k2      "0B9cD6++AME+A7/oR7Y2xvPRHX3cHA2z7w+LbObd/9Y="
        raw     #(t2/select-one-fn :encrypted_content :metabot_prompt_snapshot :id %)
        through #(t2/select-one-fn :encrypted_content :model/MetabotPromptSnapshot :id %)]
    (mt/with-model-cleanup [:model/MetabotPromptSnapshot]
      (testing "the column is in the list that key rotation and a newly set key cover"
        (is (some #{[:metabot_prompt_snapshot :encrypted_content]} @#'mdb.encryption/encrypted-string-columns)))
      (let [id (encryption-test/with-secret-key k1
                 (let [[{:keys [id]}] (metabot-prompt-snapshot/create-metabot-prompt-snapshots!
                                       [(row "custom_instructions" :encrypted_content text)])]
                   (testing "with an encryption key, the table does not hold the plain text"
                     (is (not= text (raw id)))
                     (is (not (str/includes? (raw id) "reorganization")))
                     (is (encryption/possibly-encrypted-string? (raw id))))
                   (testing "the model returns the plain text"
                     (is (= text (through id))))
                   (testing "a key rotation re-encrypts the column"
                     (#'mdb.encryption/reencrypt-encrypted-column!
                      :metabot_prompt_snapshot :encrypted_content
                      #(encryption/maybe-encrypt % {:secret-key (encryption/validate-and-hash-secret-key k2)})
                      false))
                   id))]
        (testing "after the rotation the model returns the plain text with the new key"
          (encryption-test/with-secret-key k2
            (is (= text (through id)))))
        (testing "and not with the old key"
          (encryption-test/with-secret-key k1
            (is (thrown? Exception (through id)))))))
    (testing "with no encryption key the column holds the text as it is"
      (mt/with-model-cleanup [:model/MetabotPromptSnapshot]
        (encryption-test/with-secret-key nil
          (let [[{:keys [id]}] (metabot-prompt-snapshot/create-metabot-prompt-snapshots!
                                [(row "custom_instructions" :encrypted_content text)])]
            (is (= text (raw id) (through id)))))))))

;;; ------------------------------------------------ The writes ------------------------------------------------

(deftest same-inputs-store-each-text-once-test
  (with-chat-instructions "Answer in French."
    (do-with-turns!
     (fn [turn!]
       (let [a (:message (turn!))
             b (:message (turn!))]
         (testing "two turns with the same inputs leave one row of each kind"
           (is (= {"system_prompt" 1 "tools" 1 "custom_instructions" 1} (kinds))))
         (testing "and both messages name the same rows"
           (is (=? {:system_prompt_hash       #"[0-9a-f]{64}"
                    :tools_hash               #"[0-9a-f]{64}"
                    :custom_instructions_hash #"[0-9a-f]{64}"}
                   a))
           (is (= (select-keys a [:system_prompt_hash :tools_hash :custom_instructions_hash])
                  (select-keys b [:system_prompt_hash :tools_hash :custom_instructions_hash])))
           (is (= (set (map (juxt :kind :hash) (snapshots)))
                  #{["system_prompt" (:system_prompt_hash a)]
                    ["tools" (:tools_hash a)]
                    ["custom_instructions" (:custom_instructions_hash a)]}))))))))

(deftest custom-instructions-edit-adds-one-row-test
  (do-with-turns!
   (fn [turn!]
     (let [first-turn  (with-chat-instructions "Answer in French."
                         (:message (turn!)))
           before      (set (map :id (snapshots)))
           second-turn (with-chat-instructions "Answer in Czech."
                         (:message (turn!)))
           added       (remove (comp before :id) (snapshots))]
       (testing "an edit of the custom instructions adds one custom_instructions row and no other row"
         (is (= [["custom_instructions" (prompt-fingerprint/sha256-hex "Answer in Czech.")]]
                (map (juxt :kind :hash) added)))
         (is (= (:system_prompt_hash first-turn) (:system_prompt_hash second-turn))))
       (testing "the row of the old version stays"
         (is (= {"system_prompt" 1 "tools" 1 "custom_instructions" 2} (kinds)))
         (is (= #{"Answer in French." "Answer in Czech."}
                (set (keep :encrypted_content (snapshots))))))
       (testing "for every row, the SHA-256 of its plain text is its hash"
         (is (= 4 (count (snapshots))))
         (doseq [snapshot (snapshots)]
           (is (= (:hash snapshot) (prompt-fingerprint/sha256-hex (plain-text snapshot)))
               (:kind snapshot))))))))

(deftest concurrent-turns-store-one-row-test
  (let [text     (str "A prompt that two turns store at the same time " (random-uuid))
        snapshot {:kind "system_prompt" :hash (prompt-fingerprint/sha256-hex text) :text text}
        rows     #(t2/count :model/MetabotPromptSnapshot :kind "system_prompt" :hash (:hash snapshot))]
    (mt/with-model-cleanup [:model/MetabotPromptSnapshot]
      (testing "a turn that finds no row and then loses the insert to another turn treats the row as stored"
        (prompt-snapshots/store-prompt-snapshots! [snapshot])
        (let [exists? (mt/original-fn #'metabot.db/prompt-snapshot-exists?)
              calls   (atom 0)]
          (log.capture/with-log-messages-for-level [messages [metabase-enterprise.metabot.prompt-snapshots :warn]]
            ;; the first check of the second turn runs before the first turn's insert
            (mt/with-dynamic-fn-redefs [metabot.db/prompt-snapshot-exists?
                                        (fn [kind hash]
                                          (if (= 1 (swap! calls inc))
                                            false
                                            (exists? kind hash)))]
              (is (nil? (prompt-snapshots/store-prompt-snapshots! [snapshot]))))
            (is (= 2 @calls))
            (is (= [] (messages)))
            (is (= 1 (rows))))))
      (testing "turns that finish at the same time leave one row and no error"
        (let [text     (str "Another prompt " (random-uuid))
              snapshot {:kind "system_prompt" :hash (prompt-fingerprint/sha256-hex text) :text text}
              start    (promise)]
          (log.capture/with-log-messages-for-level [messages [metabase-enterprise.metabot.prompt-snapshots :warn]]
            (let [writers (doall (repeatedly 8 #(future @start (prompt-snapshots/store-prompt-snapshots! [snapshot]))))]
              (deliver start true)
              (run! deref writers))
            (is (= [] (messages)))
            (is (= 1 (t2/count :model/MetabotPromptSnapshot :kind "system_prompt" :hash (:hash snapshot))))))))))

(deftest failed-insert-does-not-fail-the-turn-test
  (with-chat-instructions "Never mention the Q3 reorganization."
    (do-with-turns!
     (fn [turn!]
       (log.capture/with-log-messages-for-level [messages [metabase-enterprise.metabot.prompt-snapshots :warn]]
         (let [message (mt/with-dynamic-fn-redefs [metabot-prompt-snapshot/create-metabot-prompt-snapshots!
                                                   (fn [rows]
                                                     (throw (ex-info (str "insert failed for " (pr-str rows)) {})))]
                         (:message (turn!)))]
           (testing "the turn finishes"
             (is (true? (:finished message)))
             (is (nil? (:error message))))
           (testing "the assistant row holds the hashes"
             (is (=? {:prompt_template          "internal_v2.selmer"
                      :prompt_template_hash     #"[0-9a-f]{64}"
                      :system_prompt_hash       #"[0-9a-f]{64}"
                      :tools_hash               #"[0-9a-f]{64}"
                      :custom_instructions_hash (prompt-fingerprint/sha256-hex "Never mention the Q3 reorganization.")}
                     message)))
           (testing "no row is stored"
             (is (= {} (kinds))))
           (testing "each failure is logged, by kind and hash, without the text or the exception's message"
             (is (= #{"system_prompt" "tools" "custom_instructions"}
                    (set (map #(second (re-find #"store the (\w+) snapshot" (:message %))) (messages)))))
             (is (every? #(= :warn (:level %)) (messages)))
             (is (not-any? #(str/includes? (pr-str %) "reorganization") (messages))))
           (testing "the read function returns nil for the parts that were not stored"
             (is (= {:system-prompt nil :tools nil :custom-instructions nil}
                    (prompt-snapshots/turn-prompt message))))))))))

(defn- do-with-oss-prompt-snapshots!
  "Call `f` with the OSS implementation of [[prompt-snapshots/store-prompt-snapshots!]] in effect, as on an instance
  with no EE code."
  [f]
  (let [registry @#'defenterprise/registry
        before   @registry]
    (try
      (swap! registry update 'metabase-enterprise.metabot.prompt-snapshots/store-prompt-snapshots! dissoc :ee)
      (f)
      (finally
        (reset! registry before)))))

(deftest oss-writes-no-rows-test
  (do-with-turns!
   (fn [turn!]
     (let [message (do-with-oss-prompt-snapshots! #(:message (turn!)))]
       (testing "OSS writes no row to the table"
         (is (= [] (snapshots))))
       (testing "OSS writes the hashes"
         (is (=? {:system_prompt_hash #"[0-9a-f]{64}" :tools_hash #"[0-9a-f]{64}"} message)))
       (testing "the same turn in EE writes the rows"
         (turn!)
         (is (= {"system_prompt" 1 "tools" 1} (kinds))))))))

(deftest custom-instructions-never-reach-plain-text-test
  (let [instructions "Never mention the Q3 reorganization."]
    (with-chat-instructions instructions
      (do-with-turns!
       (fn [turn!]
         (let [{:keys [request]} (turn!)]
           (is (str/includes? (:system request) instructions) "the turn sent the instructions")
           (testing "no content value of any row holds the instructions"
             (is (= 3 (count (snapshots))))
             (is (not-any? #(str/includes? (str (:content %)) "reorganization") (snapshots)))
             ;; the raw table, not the model
             (is (not-any? #(str/includes? (str (:content %)) "reorganization")
                           (t2/select :metabot_prompt_snapshot))))
           (testing "the system_prompt row holds the placeholder exactly once"
             (let [[prompt] (filter #(= "system_prompt" (:kind %)) (snapshots))]
               (is (= 2 (count (str/split (:content prompt) (re-pattern placeholder) -1))))
               (is (= (:system request)
                      (str/replace (:content prompt) placeholder instructions)))))))))))

(deftest no-custom-instructions-no-placeholder-test
  (testing "a turn that sent no custom instructions writes no custom_instructions row"
    (do-with-turns!
     (fn [turn!]
       (let [{:keys [request message]} (turn!)
             [prompt]                  (filter #(= "system_prompt" (:kind %)) (snapshots))]
         (is (= {"system_prompt" 1 "tools" 1} (kinds)))
         (is (nil? (:custom_instructions_hash message)))
         (is (not (str/includes? (:content prompt) placeholder)))
         (is (= (:system request) (:content prompt)))))))
  (testing "nor does a turn on a template that does not render them, with the setting set"
    (with-chat-instructions "Answer in French."
      (do-with-turns!
       (fn [turn!]
         (let [{:keys [request message]} (turn! {:profile-id "explorations"})
               [prompt]                  (filter #(= "system_prompt" (:kind %)) (snapshots))]
           (is (= "explorations.selmer" (:prompt_template message)))
           (is (= {"system_prompt" 1 "tools" 1} (kinds)))
           (is (nil? (:custom_instructions_hash message)))
           (is (not (str/includes? (:system request) "Answer in French.")))
           (is (not (str/includes? (:content prompt) placeholder)))
           (is (= (:system request) (:content prompt)))))))))

(defn- exact-replay
  "Assert that the turn stored its system prompt and that it reads back exactly."
  [{:keys [request message]}]
  (is (some? (:system_prompt_hash message)))
  (is (= (:system request) (:system-prompt (prompt-snapshots/turn-prompt message)))))

(deftest placeholder-in-user-text-test
  (testing "custom instructions that hold the placeholder string"
    (let [instructions (str "Keep " placeholder " as it is. Never mention the Q3 reorganization.")]
      (with-chat-instructions instructions
        (do-with-turns!
         (fn [turn!]
           (let [{:keys [message] :as turn} (turn!)]
             (is (true? (:finished message)))
             (is (nil? (:error message)))
             (is (not-any? #(str/includes? (str (:content %)) "reorganization") (snapshots)))
             (exact-replay turn)
             (is (= instructions (:custom-instructions (prompt-snapshots/turn-prompt message))))))))))
  (testing "custom instructions that are the placeholder string"
    (with-chat-instructions placeholder
      (do-with-turns!
       (fn [turn!]
         (let [{:keys [message] :as turn} (turn!)]
           (is (true? (:finished message)))
           (exact-replay turn))))))
  (testing "a research plan that holds the placeholder string, with custom instructions set"
    (with-chat-instructions "Never mention the Q3 reorganization."
      (do-with-turns!
       (fn [turn!]
         (let [{:keys [request message] :as turn}
               (turn! {:profile-id "explorations"
                       :context    {:research_plan {:name      (str "Plan " placeholder)
                                                    :groups    [{:block_id   "metric:42"
                                                                 :metric     {:id 42 :name "Revenue"}
                                                                 :dimensions [{:id "d1" :name "Region"}]}]
                                                    :timelines []}}})]
           (is (true? (:finished message)))
           (is (nil? (:error message)))
           (is (str/includes? (:system request) placeholder) "the plan reached the prompt")
           (is (not-any? #(str/includes? (str (:content %)) "reorganization") (snapshots)))
           (is (nil? (:custom_instructions_hash message)))
           (exact-replay turn)))))))

;;; ------------------------------------------------ The replay ------------------------------------------------

(defn- replays?
  "Assert that [[prompt-snapshots/turn-prompt]], which reads only the app database, returns what the turn sent."
  [{:keys [request message]} custom-instructions]
  (let [replay (prompt-snapshots/turn-prompt message)]
    (is (some? (:system request)))
    (testing "the system prompt, byte for byte"
      (is (= (:system request) (:system-prompt replay))))
    (testing "the tool declarations"
      (is (= (:tools request) (:tools replay))))
    (testing "the custom instructions"
      (is (= custom-instructions (:custom-instructions replay)))
      (when custom-instructions
        (is (str/includes? (:system-prompt replay) custom-instructions))))))

(def ^:private research-plan
  {:name      "Why was revenue down?"
   :groups    [{:block_id   "metric:42"
                :metric     {:id 42 :name "Revenue"}
                :dimensions [{:id "d1" :name "Region"}]}]
   :timelines []})

(deftest replay-without-custom-instructions-test
  (do-with-turns!
   (fn [turn!]
     (testing "the internal profile: base template, shared snippets, skill catalog"
       (let [turn (turn! {:profile-id "internal"})]
         (is (= "internal_v2.selmer" (:prompt_template (:message turn))))
         (is (str/includes? (:system (:request turn)) "load_skill"))
         (replays? turn nil)))
     (testing "the sql profile: always-on skill bodies"
       (let [turn (turn! {:profile-id "sql" :context {:capabilities ["permission:write_sql_queries"]}})]
         (is (= "sql-querying-only.selmer" (:prompt_template (:message turn))))
         (replays? turn nil)))
     (testing "explorations with a research plan: a profile hook variable"
       (let [turn (turn! {:profile-id "explorations" :context {:research_plan research-plan}})]
         (is (str/includes? (:system (:request turn)) "Why was revenue down?"))
         (replays? turn nil)))
     (testing "embedding_next in a host app: a profile hook variable"
       (let [turn (turn! {:profile-id "embedding_next" :headers {"x-metabase-client" "embedding-sdk-react"}})]
         (is (str/includes? (:system (:request turn)) "Never write SQL"))
         (replays? turn nil)))
     (testing "a user without the SQL permission: permission flags"
       (let [;; the SQL capability is kept only for a user who can write native queries on some database, so
             ;; the test database must exist
             _       (mt/id)
             context {:capabilities ["permission:write_sql_queries"]}
             with    (turn! {:profile-id "internal" :context context})
             without (turn! {:profile-id  "internal"
                             :context     context
                             :permissions (assoc scope/all-yes-permissions :permission/metabot-sql-generation :no)})]
         (is (not= (:system (:request with)) (:system (:request without))))
         (replays? without nil))))))

(deftest replay-with-custom-instructions-test
  (testing "each template that renders the custom instructions"
    (doseq [[label opts retrieval? text]
            [["internal" {:profile-id "internal"} true "Chat: answer in French."]
             ["embedding_next" {:profile-id "embedding_next"} true "Chat: answer in French."]
             ["sql" {:profile-id "sql" :context {:capabilities ["permission:write_sql_queries"]}} true "SQL: use CTEs."]
             ["nlq" {:profile-id "nlq"} true "NLQ: prefer metrics."]
             ["nlq served by the fallback" {:profile-id "nlq"} false "NLQ: prefer metrics."]]]
      (testing label
        (mt/with-premium-features #{:ai-controls}
          (mt/with-temporary-setting-values [metabot-chat-system-prompt "Chat: answer in French."
                                             metabot-sql-system-prompt  "SQL: use CTEs."
                                             metabot-nlq-system-prompt  "NLQ: prefer metrics."]
            (mt/with-dynamic-fn-redefs [entity-retrieval/entity-retrieval-available? (constantly retrieval?)]
              (do-with-turns!
               (fn [turn!]
                 (let [turn (turn! opts)]
                   (when (= "nlq" (:profile-id opts))
                     (is (= (if retrieval?
                              "natural-language-querying-only.selmer"
                              "natural-language-querying-fallback.selmer")
                            (:prompt_template (:message turn)))))
                   (replays? turn text)))))))))))

(deftest replay-verbatim-custom-instructions-test
  (testing "custom instructions with Selmer syntax and with characters that HTML escapes come back as they were sent"
    (let [text "Use {{ x }} and {% if y %}never{% endif %}.\nKeep <b>tags</b>, R&D, \"quotes\" and 'apostrophes'.\n$1 \\1"]
      (with-chat-instructions text
        (do-with-turns!
         (fn [turn!]
           (let [turn (turn!)]
             (is (str/includes? (:system (:request turn)) text) "the text is sent verbatim")
             (replays? turn text))))))))

(deftest replay-with-encryption-key-test
  (testing "with an encryption key, the custom instructions are decrypted on read"
    (let [text "Never mention the Q3 reorganization."]
      (do-with-turns!
       (fn [turn!]
         ;; The setting is set before the key is: under the key, a read of the other settings of the shared test
         ;; database would refuse their plain values.
         (let [turn (with-chat-instructions text
                      (turn!))]
           (encryption-test/with-secret-key "Orw0AAyzkO/kPTLJRxiyKoBHXa/d6ZcO+p+gpZO/wSQ="
             (t2/delete! :model/MetabotPromptSnapshot)
             (prompt-snapshots/store-prompt-snapshots!
              [{:kind "custom_instructions" :hash (prompt-fingerprint/sha256-hex text) :text text}
               {:kind "system_prompt" :hash (:system_prompt_hash (:message turn))
                :text (str/replace (:system (:request turn)) text placeholder)}
               {:kind "tools" :hash (:tools_hash (:message turn)) :text (:tools (:request turn))}])
             (is (not (str/includes? (t2/select-one-fn :encrypted_content :metabot_prompt_snapshot
                                                       :kind "custom_instructions")
                                     "reorganization"))
                 "the table holds no plain text")
             (replays? turn text))))))))

(deftest read-function-without-snapshots-test
  (testing "for a message whose snapshot rows were trimmed, the read function returns nil for those parts"
    (with-chat-instructions "Answer in French."
      (do-with-turns!
       (fn [turn!]
         (let [{:keys [message] :as turn} (turn!)]
           (replays? turn "Answer in French.")
           (t2/delete! :model/MetabotPromptSnapshot :kind "tools")
           (is (=? {:system-prompt string? :tools nil :custom-instructions "Answer in French."}
                   (prompt-snapshots/turn-prompt message)))
           (testing "without the custom instructions the system prompt cannot be rebuilt, so it is nil"
             (t2/delete! :model/MetabotPromptSnapshot :kind "custom_instructions")
             (is (= {:system-prompt nil :tools nil :custom-instructions nil}
                    (prompt-snapshots/turn-prompt message))))
           (t2/delete! :model/MetabotPromptSnapshot)
           (is (= {:system-prompt nil :tools nil :custom-instructions nil}
                  (prompt-snapshots/turn-prompt message))))))))
  (testing "for a message with no hashes, as from before the snapshots, it returns nil and does not throw"
    (is (= {:system-prompt nil :tools nil :custom-instructions nil}
           (prompt-snapshots/turn-prompt {:id 1 :role :assistant})))
    (is (= {:system-prompt nil :tools nil :custom-instructions nil}
           (prompt-snapshots/turn-prompt {:id 1 :system_prompt_hash nil :tools_hash nil :custom_instructions_hash nil})))))
