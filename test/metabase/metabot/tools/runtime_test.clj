(ns metabase.metabot.tools.runtime-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.lib-be.core :as lib-be]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.metabot.tools.save-entity :as save-entity]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Fixtures ------------------------------------------------------

(tools.error/defrecoverable runtime-test-no-widget!
  "There is no widget with that id."
  {:payload [:map {:closed true} [:id :int]]}
  [{:keys [id]}]
  {:message  (str "Widget " id " does not exist.")
   :recovery [{:uses #{"search"}        :text "Call `search` to find a widget id."}
              {:uses #{"read_resource"} :text "Or call `read_resource` on the widget collection."}]})

(tools.error/defrecoverable runtime-test-quoted-failure!
  "Quote a database error as `run_query` does."
  {:payload [:map {:closed true} [:database-error :string]]
   :quoted  {:database-error pr-str}}
  [{:keys [database-error]}]
  {:message  (str "The database said: " (pr-str database-error))
   :recovery []})

(tools.error/defrecoverable runtime-test-branching-quoted-failure!
  "Quote a database error after a prefix chosen from its contents.
   One prefix includes a class name."
  {:payload [:map {:closed true} [:database-error :string]]
   :quoted  {:database-error pr-str}}
  [{:keys [database-error]}]
  {:message  (str (if (str/includes? database-error "syntax")
                    "clojure.lang.ExceptionInfo: The query has invalid syntax. "
                    "The database said: ")
                  (pr-str database-error))
   :recovery []})

(tools.error/defrecoverable runtime-test-misquoted-failure!
  "Declare a quoted database error but write its value without quotes."
  {:payload [:map {:closed true} [:database-error :string]]
   :quoted  {:database-error pr-str}}
  [{:keys [database-error]}]
  {:message  (str "The database said: " database-error)
   :recovery []})

(defn- tool
  "A one-off `Tool` with `declared` and a body of `f`, for the runtime to drive."
  [declared f]
  (reify tools/Tool
    (declaration [_] declared)
    (handle [_ args ctx] (f args ctx))))

(def ^:private happy-tool
  (tool {:name "happy" :description "Always works."
         :args [:map {:closed true} [:n :int]]}
        (fn [{:keys [n]} ctx] {:output (str "got " n " in " (:profile-id ctx))})))

(def ^:private provider-cache-tool
  (tool {:name "provider_cache" :description "Says whether a metadata provider cache is bound."
         :args [:map {:closed true}]}
        (fn [_ _] {:output (str "cache: " (some? (lib-be/metadata-provider-cache)))})))

(def ^:private recoverable-tool
  (tool {:name "boom" :description "Raises a declared recoverable error."
         :args [:map {:closed true} [:id :int]]}
        (fn [{:keys [id]} _] (runtime-test-no-widget! {:id id}))))

(def ^:private unrecoverable-tool
  (tool {:name "give_up" :description "Gives up in a way only the user can act on."
         :args [:map {:closed true}]}
        (fn [_ _] (tools.error/unrecoverable!
                   ::out-of-cheese {:user-message "Out of cheese. Redo from start."}))))

(def ^:private silent-unrecoverable-tool
  (tool {:name "give_up_quietly" :description "Gives up without a user-facing message."
         :args [:map {:closed true}]}
        (fn [_ _] (tools.error/unrecoverable! ::no-comment))))

(def ^:private crashing-tool
  (tool {:name "crash" :description "Throws an undeclared exception."
         :args [:map {:closed true}]}
        (fn [_ _] (throw (ex-info "SELECT * FROM secrets failed: clojure.lang.ExceptionInfo at line 1"
                                  {:password "hunter2"})))))

(def ^:private jvm-failing-tool
  (tool {:name "jvm_failure" :description "Overflows its stack or gets interrupted."
         :args [:map {:closed true} [:kind [:enum "overflow" "interrupt"]]]}
        (fn [{:keys [kind]} _]
          (throw (case kind
                   "overflow"  (StackOverflowError.)
                   "interrupt" (InterruptedException.))))))

(def ^:private writing-tool
  (tool {:name "write" :description "Writes, then fails."
         :args [:map {:closed true} [:declared {:optional true} :boolean]]
         :metabot/writes? true}
        (fn [{:keys [declared]} _]
          (if declared
            (tools.error/unrecoverable! ::out-of-ink {:user-message "Out of ink."})
            (throw (ex-info "Connection reset after the commit" {}))))))

(def ^:private bad-shape-tool
  (tool {:name "bad_shape" :description "Returns something that is not a result."
         :args [:map {:closed true}]}
        (fn [_ _] {:outputs "a typo for :output"})))

(def ^:private scoped-tool
  (tool {:name "scoped" :description "Needs a scope."
         :args [:map {:closed true}] :scope "agent:sql:create"}
        (fn [_ _] {:output "ok"})))

(def ^:private object-tool
  (tool {:name "build" :description "Takes an object argument, and a list of them."
         :args [:map {:closed true} [:query :map] [:filters {:optional true} [:sequential :map]]]}
        (fn [{:keys [query]} _] {:output (str "keys: " (pr-str (keys query)))})))

(def ^:private memory-tool
  (tool {:name "memory" :description "Reads the memory atom out of ctx."
         :args [:map {:closed true}]}
        (fn [_ ctx] {:output (str "memory: " (pr-str (some-> (:memory-atom ctx) deref)))})))

(def ^:private multi-item-tool
  "A single-card tool that can also take several. The runtime never asks which it is."
  (reify
    tools/Tool
    (declaration [_] {:name "read_many" :description "Reads one card."
                      :args [:map {:closed true} [:id :int]]})
    (handle [_ {:keys [id]} _ctx]
      (tools/with-entity {:kind :card :id id}
        (if (even? id)
          {:output (str "card " id " contents")}
          (throw (ex-info "nope" {:status-code 404})))))
    tools/BatchedTool
    (batched-declaration [_ declared]
      (-> declared
          (assoc :description "Reads several cards.")
          (assoc :args [:map {:closed true} [:ids [:sequential {:min 1} :int]]])))
    (batched-args [_ {:keys [ids]}] (mapv (fn [id] {:id id}) ids))
    (compose [_ entries _ctx] (tools/concatenated entries))))

(def ^:private entries
  (tools/entries [happy-tool provider-cache-tool recoverable-tool unrecoverable-tool silent-unrecoverable-tool
                  crashing-tool jvm-failing-tool writing-tool bad-shape-tool scoped-tool memory-tool object-tool
                  multi-item-tool]))

(def ^:private all-tool-names
  (into #{"search" "read_resource"} (keys entries)))

(defn- ctx
  ([] (ctx {}))
  ([overrides]
   (merge {:profile-id :sql :metabot nil :tool-names all-tool-names
           ;; The runtime takes the user's scope from ctx rather than reading
           ;; `metabase.metabot.scope/*current-user-scope*` — see `::ctx`.
           :user-scope api-scope/unrestricted}
          overrides)))

(defn- invoke
  ([tool-name args] (invoke (ctx) tool-name args))
  ([ctx tool-name args]
   (binding [scope/*current-user-scope* #{"agent:content:read"}]
     (tools.runtime/invoke entries ctx tool-name args))))

;;; ------------------------------------------------ Success -------------------------------------------------------

(deftest ^:parallel success-is-the-absence-of-an-error-test
  (let [outcome (invoke "happy" {:n 3})]
    (is (= {:output "got 3 in :sql"} outcome))
    (is (nil? (:error outcome)))
    (is (mr/validate ::tools.runtime/outcome outcome))
    (testing "nothing has to look at :structured-output to tell success from failure"
      (is (nil? (:structured-output outcome))))))

(deftest ^:parallel ctx-is-passed-to-the-handler-test
  (is (= {:output "got 1 in :nlq"} (invoke (ctx {:profile-id :nlq}) "happy" {:n 1}))))

(deftest ^:parallel tool-call-has-metadata-provider-cache-test
  (testing "a tool runs with one metadata provider cache for its whole call"
    (is (nil? (lib-be/metadata-provider-cache)))
    (is (= {:output "cache: true"} (invoke "provider_cache" {})))))

(deftest ^:parallel memory-reaches-every-tool-test
  (testing "there is no per-tool memory allowlist: a tool gets the atom when the run has one"
    (is (= {:output "memory: {:state {}}"}
           (invoke (ctx {:memory-atom (atom {:state {}})}) "memory" {}))))
  (testing "and nil outside a conversation-backed run"
    (is (= {:output "memory: nil"} (invoke "memory" {})))))

(deftest ^:parallel stringified-scalars-are-coerced-test
  (testing "models send numbers as JSON strings; the tool's own schema says what to parse"
    (is (= {:output "got 7 in :sql"} (invoke "happy" {:n "7"})))))

;;; ------------------------------------------------ Validation ----------------------------------------------------

(deftest ^:parallel unknown-tool-test
  (let [outcome (invoke "nope" {})]
    (is (= {:class :validation :code :unknown-tool} (:error outcome)))
    (testing "the message lists what this profile does have, so the model can pick one"
      (is (str/starts-with? (:output outcome) "Tool `nope` does not exist. Available tools: "))
      (is (str/includes? (:output outcome) "happy")))))

(deftest ^:parallel invalid-arguments-test
  (let [outcome (invoke "happy" {:m 1})]
    (is (= {:class :validation :code :invalid-arguments} (:error outcome)))
    (is (= "Invalid tool arguments: `m` is not a supported argument. `n` is required."
           (:output outcome)))))

(deftest ^:parallel malformed-json-text-argument-test
  (let [message (fn [problem]
                  (str "Invalid tool arguments: `query` was sent as a string of JSON text, and " problem
                       ". Fix the JSON and send the value itself, not a quoted string."))]
    (testing "quoted JSON text that does not parse: the message says it was quoted and where it breaks"
      (is (= (message "the text is not valid JSON near line 1, column 26")
             (:output (invoke "build" {:query "{\"stages\": [{\"limit\": 1}]]}"})))))
    (testing "text with leading whitespace"
      (is (= (message "the text is not valid JSON near line 1, column 9")
             (:output (invoke "build" {:query "  {\"a\": ]"})))))
    (testing "text that ends early"
      (is (= (message "the text ends before the JSON is complete")
             (:output (invoke "build" {:query "{\"stages\": [1"})))))
    (testing "a parse failure without a location, such as a number too long to read"
      (is (= (message "the text is not valid JSON")
             (:output (invoke "build" {:query (str "{\"limit\": " (apply str (repeat 1200 "1")) "}")})))))
    (testing "a plain string keeps the type message"
      (is (= "Invalid tool arguments: `query` invalid type; received a string."
             (:output (invoke "build" {:query "orders"})))))
    (testing "list elements that break the same way share one sentence"
      (is (= (str "Invalid tool arguments: `filters[0]` and `[1]` were sent as strings of JSON text, and the text is "
                  "not valid JSON near line 1, column 7. Fix the JSON and send the values themselves, not quoted "
                  "strings.")
             (:output (invoke "build" {:query {} :filters ["{\"a\": ]" "{\"b\": ]"]})))))))

;;; ------------------------------------------------ Null fields ---------------------------------------------------

(defn- ops-tool
  "A tool named `tool-name` that takes a `note` and a list of closed `ops`, and returns the arguments it got.
  `op-props` are added to the properties of the op schema."
  [tool-name op-props]
  (tool {:name        tool-name
         :description "Takes ops."
         :args        [:map {:closed true}
                       [:note {:optional true} [:maybe :string]]
                       [:ops [:sequential [:map (merge {:closed true} op-props)
                                           [:op :string]
                                           [:a {:optional true} :int]]]]]}
        (fn [args _] {:output (pr-str args)})))

(defn- invoke-one
  "Invokes `tool-impl` alone with `args`."
  [tool-impl args]
  (let [tool-name (:name (tools/declaration tool-impl))]
    (tools.runtime/invoke (tools/entries [tool-impl]) (ctx) tool-name args)))

(deftest ^:parallel null-fields-transformer-is-opt-in-test
  (let [opted-in (ops-tool "opted_in" {:decode/llm-null-fields #(cond-> % (map? %) u/remove-nils)})
        plain    (ops-tool "plain" {})]
    (testing "an op schema with the decoder loses its null fields before the check"
      (is (= {:output (pr-str {:ops [{:op "x"}]})}
             (invoke-one opted-in {:ops [{:op "x", :b nil}]}))))
    (testing "the decoder acts only on the schema that declares it: a top-level null stays"
      (is (= {:output (pr-str {:note nil, :ops [{:op "x", :a 1}]})}
             (invoke-one opted-in {:note nil, :ops [{:op "x", :a 1, :b nil}]}))))
    (testing "a schema without the decoder keeps its nulls, so a foreign key is refused"
      (is (= "Invalid tool arguments: `ops[0].b` is not a supported argument."
             (:output (invoke-one plain {:ops [{:op "x", :b nil}]}))))
      (is (= {:output (pr-str {:note nil, :ops [{:op "x"}]})}
             (invoke-one plain {:note nil, :ops [{:op "x"}]}))))))

(deftest ^:parallel save-entity-keeps-null-collection-test
  (testing "save_entity still gets `collection_id: null`, which means the root collection"
    (let [received (atom nil)
          capture  (tool (tools/declaration save-entity/save-entity-tool)
                         (fn [args _] (reset! received args) {:output "saved"}))
          args     {:chart_id    "A"
                    :name        "Orders"
                    :description "Orders per month."
                    :destination {:target_type "collection", :collection_id nil}}]
      (is (= {:output "saved"} (invoke-one capture args)))
      (is (= args @received)))))

;;; ------------------------------------------------ Recoverable ---------------------------------------------------

(deftest ^:parallel recoverable-renders-message-then-steps-test
  (let [outcome (invoke "boom" {:id 9})]
    (is (= {:class :recoverable :code ::runtime-test-no-widget} (:error outcome)))
    (is (= ["Widget 9 does not exist."
            "Call `search` to find a widget id."
            "Or call `read_resource` on the widget collection."]
           (str/split-lines (:output outcome))))
    (is (mr/validate ::tools.runtime/outcome outcome))))

(deftest ^:parallel recovery-steps-are-filtered-by-profile-test
  (testing "a step naming a tool this turn does not have is dropped, not rewritten"
    (is (= ["Widget 9 does not exist."
            "Call `search` to find a widget id."]
           (str/split-lines
            (:output (invoke (ctx {:tool-names #{"boom" "search"}}) "boom" {:id 9}))))))
  (testing "and with neither tool only the message survives"
    (is (= ["Widget 9 does not exist."]
           (str/split-lines
            (:output (invoke (ctx {:tool-names #{"boom"}}) "boom" {:id 9})))))))

;;; ----------------------------------------------- Unrecoverable --------------------------------------------------

(deftest ^:parallel unrecoverable-tells-the-model-only-the-code-test
  (let [outcome (invoke "give_up" {})]
    (is (= "This call failed and the user was shown the error (:metabase.metabot.tools.runtime-test/out-of-cheese). Don't retry it."
           (:output outcome)))
    (testing "the user-facing message rides on :error and never becomes :output"
      (is (= {:class        :unrecoverable
              :code         ::out-of-cheese
              :user-message "Out of cheese. Redo from start."}
             (:error outcome)))
      (is (not (str/includes? (:output outcome) "Out of cheese"))))))

(deftest ^:parallel unrecoverable-without-a-user-message-test
  (testing "no :user-message means the frontend shows its generic error; nothing is invented here"
    (is (= {:class :unrecoverable :code ::no-comment}
           (:error (invoke "give_up_quietly" {}))))))

(deftest ^:parallel an-undeclared-exception-is-unrecoverable-and-leaks-nothing-test
  (let [outcome (invoke "crash" {})]
    (is (= {:class :unrecoverable :code :internal} (:error outcome)))
    (is (= (str "This call failed with an unexpected error. Don't retry the same call before the user's next "
                "message: try another approach, or tell the user it failed.")
           (:output outcome)))
    (testing "neither the exception message nor its ex-data reaches the model"
      (doseq [secret ["SELECT" "secrets" "clojure.lang" "hunter2"]]
        (is (not (str/includes? (:output outcome) secret))
            (str "leaked " secret))))))

(deftest ^:parallel a-tool-that-writes-ends-the-turn-on-an-undeclared-failure-test
  (testing "the write may have happened, so the user is told to check before trying again"
    (is (= {:output "This call failed and the user was shown the error (:unconfirmed-write). Don't retry it."
            :error  {:class        :unrecoverable
                     :code         :unconfirmed-write
                     :user-message (str "Something went wrong. The change may have been saved, "
                                        "so check before you try again.")}}
           (invoke "write" {}))))
  (testing "a declared error passes through"
    (is (= {:class :unrecoverable :code ::out-of-ink :user-message "Out of ink."}
           (:error (invoke "write" {:declared true}))))))

(deftest ^:parallel a-wrong-handler-result-is-our-bug-not-the-models-test
  (is (= {:class :unrecoverable :code :internal} (:error (invoke "bad_shape" {})))))

(deftest ^:parallel scope-denial-is-unrecoverable-test
  (testing "the agent cannot acquire a scope, so there is no alternative path to offer it"
    (let [outcome (tools.runtime/invoke entries (ctx {:user-scope #{}}) "scoped" {})]
      (is (=? {:class :unrecoverable :code :scope-denied} (:error outcome)))
      (testing "and the user is told which tool to ask for"
        (is (str/includes? (get-in outcome [:error :user-message]) "scoped")))))
  (testing "a satisfied scope runs the tool"
    (is (= {:output "ok"}
           (tools.runtime/invoke entries (ctx {:user-scope #{"agent:sql:*"}}) "scoped" {})))))

(deftest ^:parallel invoke-never-throws-test
  (testing "every caller has to pair a tool_use with a tool_result, so nothing escapes"
    (doseq [[tool-name args] [["happy" {:n 1}] ["happy" {}] ["nope" {}] ["boom" {:id 1}]
                              ["crash" {}] ["bad_shape" {}] ["give_up" {}] ["scoped" {}]
                              ["happy" nil] ["happy" "not even a map"]]]
      (testing (str tool-name " " (pr-str args))
        (let [outcome (invoke tool-name args)]
          (is (mr/validate ::tools.runtime/outcome outcome)
              (pr-str outcome)))))))

;;; --------------------------------------------- Multiple items ---------------------------------------------------

(deftest ^:parallel the-runtime-does-not-branch-test
  (testing "it calls tools.core/call; one item or several is the tool's business"
    (let [outcome (invoke "read_many" {:ids [2 3 4]})]
      (is (nil? (:error outcome)) "a partial failure is not a failed call")
      (is (= ["card 2 contents"
              "Card 3 was not found. It may not exist, or you may not have access to it."
              "Call `search` to find the entity you want and use an id from the results."
              "card 4 contents"]
             (str/split-lines (:output outcome))))
      (is (mr/validate ::tools.runtime/outcome outcome)))))

(deftest ^:parallel the-batched-declaration-is-what-the-model-sees-test
  (testing "arguments are validated against the shape the tool was offered in"
    (is (= {:class :validation :code :invalid-arguments}
           (:error (invoke "read_many" {:id 2})))
        "the single form's args are not what this tool publishes")))

(deftest ^:parallel item-failures-are-profile-filtered-test
  (testing "the same step filtering as a failed call, in the same place"
    (is (= ["card 2 contents"
            "Card 3 was not found. It may not exist, or you may not have access to it."]
           (str/split-lines
            (:output (invoke (ctx {:tool-names #{"read_many"}}) "read_many" {:ids [2 3]})))))))

(deftest ^:parallel a-call-where-every-item-failed-is-a-failed-call-test
  (testing "nothing was delivered, so the call failed. The question this used to record was which
           error it could be — there is no code for \"your five items were five different kinds of
           missing\", and collapsing them would lose the attribution the agent needs to retry. The
           answer is that the text does not have to change: `all-items-failed` carries the composed
           per-item text as its message, so the model reads exactly what a call that lost all but
           one item would have shown it, and the `:error` is what changes."
    (let [outcome (invoke "read_many" {:ids [3 5]})]
      (is (= {:class :recoverable :code :metabase.metabot.tools.core/all-items-failed}
             (:error outcome)))
      (is (= ["Card 3 was not found. It may not exist, or you may not have access to it."
              "Call `search` to find the entity you want and use an id from the results."
              "Card 5 was not found. It may not exist, or you may not have access to it."
              "Call `search` to find the entity you want and use an id from the results."]
             (str/split-lines (:output outcome))))))
  (testing "one item surviving is still a successful call, with the failure in position"
    (is (nil? (:error (invoke "read_many" {:ids [2 3]})))))
  (testing "and the per-item steps are still filtered by profile, which is why the runtime does not
           apply its \"a message may not name a tool\" rule to this one error: the message was
           assembled from text this profile had already been filtered for."
    (is (= ["Card 3 was not found. It may not exist, or you may not have access to it."]
           (str/split-lines
            (:output (invoke (ctx {:tool-names #{"read_many"}}) "read_many" {:ids [3]})))))))

(deftest ^:parallel a-renderable-output-is-rendered-at-the-boundary-test
  (testing "a tool may return a non-string renderable; this consumer wants a string and renders it"
    (let [tool    (tool {:name "lines" :description "Returns a renderable."
                         :args [:map {:closed true}]}
                        (fn [_ _] {:output (reify tools/Renderable
                                             (render-text [_] "line one\nline two"))}))
          outcome (binding [scope/*current-user-scope* #{"*"}]
                    (tools.runtime/invoke (tools/entries [tool])
                                          (ctx {:tool-names #{"lines"}})
                                          "lines" {}))]
      (is (= {:output "line one\nline two"} outcome))
      (is (string? (:output outcome))))))

(defn- capped-tool
  "A batched-shaped tool whose item cap lives in its `:args`, with `opts` on the `:sequential`
  entry."
  [opts]
  (tool {:name "capped" :description "Takes at most 5."
         :args [:map {:closed true}
                [:uris [:sequential (merge {:min 1 :max 5} opts) :string]]]}
        (fn [_ _] {:output "ok"})))

(defn- over-the-cap
  [tool]
  (binding [scope/*current-user-scope* #{"*"}]
    (tools.runtime/invoke (tools/entries [tool])
                          (ctx {:tool-names #{"capped"}})
                          "capped" {:uris ["a" "b" "c" "d" "e" "f"]})))

(deftest ^:parallel an-item-limit-is-a-schema-fact-test
  (testing "an item cap belongs in `:args`, so the runtime rejects the call before the tool runs
           and the model is told how to repair it"
    (let [outcome (over-the-cap (capped-tool nil))]
      (is (= "Invalid tool arguments: `uris` should have at most 5 elements; received an array."
             (:output outcome)))
      (is (= {:class :validation :code :invalid-arguments} (:error outcome)))))
  (testing "the generated sentence is accurate but says nothing about what to do instead, so a tool
           with teaching to do writes its own with `:error/message`. This is what resolved the open
           question the branch recorded here: `read_resource` had a hand-written count check whose
           text was better than the generated one, and this is where that text now lives."
    (let [outcome (over-the-cap (capped-tool {:error/message "must be an array of 1 to 5 URIs"}))]
      (is (= "Invalid tool arguments: `uris` must be an array of 1 to 5 URIs; received an array."
             (:output outcome)))
      (is (= {:class :validation :code :invalid-arguments} (:error outcome))))))

;;; ------------------------------------------------- render -------------------------------------------------------

(deftest ^:parallel render-rejects-unauthored-text-test
  (testing "the dev/test assertions are what make the text rule more than a convention"
    (doseq [[label message] {"a stack-trace frame" "Failed:\n\tat clojure.core$foo.invoke(core.clj:1)"
                             "#error printing"     "Failed: #error {:cause \"boom\"}"
                             "a class name"        "Failed: clojure.lang.ExceptionInfo"
                             "an ANSI escape"      "Failed: \u001b[31mred\u001b[0m"}]
      (testing label
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"may only carry authored text"
             (tools.runtime/render {:class :validation :code :invalid-arguments :message message}
                                   all-tool-names)))))))

(deftest ^:parallel render-checks-all-but-the-quoted-text-test
  (let [render (fn [code database-error]
                 (tools.runtime/render (tools.error/classify
                                        (try (tools.error/throw-recoverable! code {:database-error database-error})
                                             (catch Throwable e e)))
                                       all-tool-names))]
    (testing "a class name inside a quoted database error is data, so the check lets it through"
      (is (= (str "The database said: " (pr-str "Column \"clojure.lang.foo\" not found"))
             (:output (render ::runtime-test-quoted-failure "Column \"clojure.lang.foo\" not found")))))
    (testing "a class name written by the error body is rejected even when it depends on quoted text"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"may only carry authored text"
           (render ::runtime-test-branching-quoted-failure "syntax error near SELECT"))))
    (testing "a declared value stays in the checked text when the body writes it without quotes"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"may only carry authored text"
           (render ::runtime-test-misquoted-failure "clojure.lang.ExceptionInfo: boom"))))))

;; Whether a declaration's text names a tool it has not declared is a property of the declaration,
;; not of a render, so `render` no longer checks it — see
;; `metabase.metabot.tools.error-test/a-declarations-text-is-profile-neutral-test`, which checks the
;; whole catalog against every tool name in the product rather than one call against one profile.

(deftest ^:parallel render-caps-the-output-test
  (doseq [error [{:class :validation :code :invalid-arguments}
                 {:class :recoverable :code ::tools/all-items-failed :recovery []}]]
    (let [outcome (tools.runtime/render (assoc error :message (apply str (repeat 5000 "x")))
                                        all-tool-names)]
      (is (= 4000 (count (:output outcome)))))))

(deftest ^:parallel runtime-codes-are-declared-test
  (testing "the agent loop and the adapters branch on these, so the list is shared rather than
           re-spelled in each place"
    (is (= {:unknown-tool      :validation
            :invalid-arguments :validation
            :scope-denied      :unrecoverable
            :internal          :unrecoverable
            :jvm-error         :unrecoverable
            :interrupted       :unrecoverable
            :unconfirmed-write :unrecoverable}
           tools.runtime/runtime-codes))
    (testing "and every one of them is reachable through invoke"
      ;; The scoped case needs a ctx that grants nothing; the rest run under the default
      ;; unrestricted one.
      (is (= #{:unknown-tool :invalid-arguments :scope-denied :internal :jvm-error :interrupted :unconfirmed-write}
             (set (keep (fn [[tool-name args overrides]]
                          (get-in (tools.runtime/invoke entries (ctx overrides) tool-name args)
                                  [:error :code]))
                        [["nope" {}]
                         ["happy" {:m 1}]
                         ["scoped" {} {:user-scope #{}}]
                         ["crash" {}]
                         ["jvm_failure" {:kind "overflow"}]
                         ["jvm_failure" {:kind "interrupt"}]
                         ["write" {}]])))))))
