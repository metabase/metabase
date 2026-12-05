(ns metabase.util.malli.fn-test
  (:require
   [clojure.test :refer :all]
   [clojure.tools.macro :as tools.macro]
   [clojure.walk :as walk]
   [metabase.config.core :as config]
   [metabase.test :as mt]
   [metabase.util.malli :as mu]
   [metabase.util.malli.fn :as mu.fn]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(deftest ^:parallel add-default-schemas-test
  (are [input expected] (= expected
                           (#'mu.fn/add-default-schemas input))
    []
    []

    '[x]
    '[x]

    '[x :- :int]
    '[x :- :int]

    '[x :- :int y]
    '[x :- :int y]

    '[{:keys [x]}]
    '[{:keys [x]} :- [:maybe :map]]

    '[{:keys [x]} y]
    '[{:keys [x]} :- [:maybe :map] y]

    '[{:keys [x]} :- [:map [:x :int]]]
    '[{:keys [x]} :- [:map [:x :int]]]

    '[{:keys [x]} :- [:map [:x :int]] {:keys [y]}]
    '[{:keys [x]} :- [:map [:x :int]] {:keys [y]} :- [:maybe :map]]

    ;; key-value varargs: add [:* :any]
    '[path opts :- :map & {:keys [token-check?], :or {token-check? true}}]
    '[path opts :- :map & {:keys [token-check?], :or {token-check? true}} :- [:* :any]]

    '[x [_ id-or-name {::keys [source-table]}]]
    '[x [_ id-or-name {::keys [source-table]}] :- [:maybe [:sequential :any]]]

    '[x [_ id-or-name {::keys [source-table]}] :- [:sequential :int]]
    '[x [_ id-or-name {::keys [source-table]}] :- [:sequential :int]]

    '[x & [_ id-or-name {::keys [source-table]}]]
    '[x & [_ id-or-name {::keys [source-table]}] :- [:* :any]]))

(deftest ^:parallel fn-schema-test
  (is (= [:function
          [:=> :cat :string]
          [:=> [:cat :any] :string]
          [:=> [:cat :int [:maybe :keyword]] :string]]
         (mu.fn/fn-schema
          (mu.fn/parse-fn-tail
           '(describe-temporal-unit :- :string
                                    ([]
                                     (describe-temporal-unit 1 nil))
                                    ([unit]
                                     (describe-temporal-unit 1 unit))
                                    ([n    :- :int
                                      unit :- [:maybe :keyword]]
                                     (str n \space (or unit :day)))))))))

(deftest ^:parallel capture-schemas-test
  (are [fn-schema expected] (= expected
                               (#'mu.fn/capture-schemas fn-schema))
    [:=> [:cat :int :int [:map [:integer? :boolean]]] :map]
    '[[:=> [:cat :int :int &input-schema-0-a] :map]
      {&input-schema-0-a [:map [:integer? :boolean]]}]

    [:function
     [:=> [:cat string? :any] keyword?]
     [:=> [:cat string? :any [:* :any]] keyword?]]
    [[:function
      [:=> [:cat '&input-schema-0-a :any]           '&return-schema]
      [:=> [:cat '&input-schema-1-a :any [:* :any]] '&return-schema]]
     {'&input-schema-0-a string?
      '&return-schema    keyword?
      '&input-schema-1-a string?}]))

(deftest ^:parallel instrumented-fn-form-test
  (are [form expected] (= expected
                          (walk/macroexpand-all (mu.fn/instrumented-fn-form {} :clj (mu.fn/parse-fn-tail form) {})))
    '([x :- :int y])
    '(let* [&f (fn* ([x y]))]
       (fn* mufn ([a b]
                  (try
                    (metabase.util.malli.fn/validate-input {} :int a)
                    (&f a b)
                    (catch java.lang.Exception error
                      (throw (metabase.util.malli.fn/fixup-stacktrace error)))))))

    '(:- :int [x :- :int y])
    '(let* [&f (fn* ([x y]))]
       (fn* mufn ([a b]
                  (try
                    (metabase.util.malli.fn/validate-input {} :int a)
                    (metabase.util.malli.fn/validate-output {} :int (&f a b))
                    (catch java.lang.Exception error
                      (throw (metabase.util.malli.fn/fixup-stacktrace error)))))))

    '(:- :int [x :- :int y] (+ x y))
    '(let* [&f (fn* ([x y] (+ x y)))]
       (fn* mufn ([a b]
                  (try
                    (metabase.util.malli.fn/validate-input {} :int a)
                    (metabase.util.malli.fn/validate-output {} :int (&f a b))
                    (catch java.lang.Exception error
                      (throw (metabase.util.malli.fn/fixup-stacktrace error)))))))

    '([x :- :int y] {:pre [(int? x)]})
    '(let* [&f (fn* ([x y]
                     {:pre [(int? x)]}))]
       (fn* mufn ([a b]
                  (try
                    (metabase.util.malli.fn/validate-input {} :int a)
                    (&f a b)
                    (catch java.lang.Exception error
                      (throw (metabase.util.malli.fn/fixup-stacktrace error)))))))

    '(:- :int
         ([x] (inc x))
         ([x :- :int y] (+ x y)))
    '(let* [&f (fn* ([x]
                     (inc x))
                 ([x y]
                  (+ x y)))]
       (fn*
         mufn
         ([a]
          (try
            (metabase.util.malli.fn/validate-output {} :int (&f a))
            (catch java.lang.Exception error
              (throw (metabase.util.malli.fn/fixup-stacktrace error)))))
         ([a b]
          (try
            (metabase.util.malli.fn/validate-input {} :int a)
            (metabase.util.malli.fn/validate-output {} :int (&f a b))
            (catch java.lang.Exception error
              (throw (metabase.util.malli.fn/fixup-stacktrace error)))))))))

(deftest ^:parallel fn-test
  (let [f (mu.fn/fn :- :int [y] y)]
    (is (= 1
           (f 1)))
    (mu/disable-enforcement
      (is (nil? (f nil))))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Invalid output:.*should be an integer"
         (f nil)))))

(deftest ^:parallel registry-test
  (mr/def ::number :int)
  (let [f (mu.fn/fn :- ::number [y] y)]
    (is (= 1
           (f 1)))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Invalid output:.*should be an integer"
         (f 1.0)))
    (mr/def ::number double?)
    (is (= 1.0
           (f 1.0)))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Invalid output:.*should be a double"
         (f 1)))))

(deftest ^:parallel varargs-test
  (let [form '(metabase.util.malli.fn/fn my-fn
                [path
                 opts :- :map
                 & {:keys [token-check?]
                    :or   {token-check? true}}]
                (merge {:path path, :token-check? token-check?} opts))]
    (is (= '(let* [&f (clojure.core/fn
                        [path opts & {:keys [token-check?], :or {token-check? true}}]
                        (merge {:path path, :token-check? token-check?} opts))]
              (clojure.core/fn
                mufn
                ([a b & {:as kvs}]
                 (try
                   (metabase.util.malli.fn/validate-input {:fn-name 'my-fn} :map b)
                   (&f a b kvs)
                   (catch java.lang.Exception error
                     (throw (metabase.util.malli.fn/fixup-stacktrace error)))))))
           (macroexpand form)))
    (is (= [:=>
            [:cat :any :map [:* :any]]
            :any]
           (mu.fn/fn-schema (mu.fn/parse-fn-tail (rest form))))))
  (let [f (mu.fn/fn my-fn
            [path
             opts :- :map
             & {:keys [token-check?]
                :or   {token-check? true}}]
            (merge {:path path, :token-check? token-check?} opts))]
    (is (= {:path "path", :token-check? true, :opts true}
           (f "path" {:opts true})))
    (is (= {:path "path", :token-check? false, :opts true}
           (f "path" {:opts true} :token-check? false)))))

(deftest ^:parallel varargs-schema-test
  (testing "Schemas on the varargs should work (#46864)"
    (let [form '(metabase.util.malli.fn/fn my-plus :- :int
                  [x :- :int
                   y :- :int
                   & more :- [:* :int]]
                  (reduce + (list* x y more)))]
      (is (= '(let* [&f (clojure.core/fn [x y & more]
                          (reduce + (list* x y more)))
                     &input-schema-0-a [:* :int]]
                (clojure.core/fn
                  mufn
                  ([a b & more]
                   (try
                     (metabase.util.malli.fn/validate-input {:fn-name 'my-plus} :int a)
                     (metabase.util.malli.fn/validate-input {:fn-name 'my-plus} :int b)
                     (metabase.util.malli.fn/validate-input {:fn-name 'my-plus} [:maybe &input-schema-0-a] more)
                     (clojure.core/->>
                      (clojure.core/apply &f a b more)
                      (metabase.util.malli.fn/validate-output {:fn-name 'my-plus} :int))
                     (catch java.lang.Exception error
                       (throw (metabase.util.malli.fn/fixup-stacktrace error)))))))
             (macroexpand form)))
      (is (= [:=>
              [:cat :int :int [:* :int]]
              :int]
             (mu.fn/fn-schema (mu.fn/parse-fn-tail (rest form))))))
    (let [f (mu.fn/fn my-plus :- :int
              [x :- :int
               y :- :int
               & more :- [:* :int]]
              (reduce + (list* x y more)))]
      (is (= 3
             (f 1 2)))
      (is (= 6
             (f 1 2 3)))
      (is (= 10
             (f 1 2 3 4))))))

(deftest ^:parallel varargs-map-schema-test
  (testing "Schemas on the varargs map should work (#46864)"
    (let [form '(metabase.util.malli.fn/fn my-plus :- :map
                  [x :- :int
                   y :- :int
                   & {:as options} :- [:map [:integer? :boolean]]]
                  {:options options, :output (+ x y)})]
      (is (= '(let* [&f (clojure.core/fn [x y & {:as options}]
                          {:options options, :output (+ x y)})
                     &input-schema-0-a [:map [:integer? :boolean]]]
                (clojure.core/fn
                  mufn
                  ([a b & {:as kvs}]
                   (try
                     (metabase.util.malli.fn/validate-input {:fn-name 'my-plus} :int a)
                     (metabase.util.malli.fn/validate-input {:fn-name 'my-plus} :int b)
                     (metabase.util.malli.fn/validate-input {:fn-name 'my-plus} &input-schema-0-a kvs)
                     (clojure.core/->>
                      (&f a b kvs)
                      (metabase.util.malli.fn/validate-output {:fn-name 'my-plus} :map))
                     (catch java.lang.Exception error
                       (throw (metabase.util.malli.fn/fixup-stacktrace error)))))))
             (macroexpand form)))
      (is (= [:=>
              [:cat :int :int [:* :any]]
              :map]
             (mu.fn/fn-schema (mu.fn/parse-fn-tail (rest form)) {:target :target/metadata}))))
    (let [f (mu.fn/fn my-plus :- :map
              [x :- :int
               y :- :int
               & {:as options} :- [:map [:integer? :boolean]]]
              {:options options, :output (+ x y)})]
      (is (= {:options {:integer? true}, :output 3}
             (f 1 2 :integer? true)))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Invalid input:"
           (f 1 2 :integer? 1)))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Invalid input:"
           (f 1 2))))))

(deftest ^:parallel parse-fn-tail-preserve-metadata-test
  (is (= 'Integer
         (-> '(^{:private true} add-ints :- :int ^{:tag Integer} [x :- :int y :- :int] (+ x y))
             mu.fn/parse-fn-tail
             :values
             :arities
             :value
             :values
             :args
             meta
             :tag))))

(mu/defn- foo :- keyword? [_x :- string?] "bad output")
(mu/defn- bar :- keyword?
  ([_x :- string? _y :- :int] "bad output")
  ([_x :- string? _y :- :int & _xs :- [:* :int]] "bad output"))

(mu/defn- works? :- keyword? [_x :- string?] :yes)

(defn from-here? [^Exception e]
  (let [top-trace (-> e (.getStackTrace) first)
        cn        (when top-trace
                    (.getClassName ^StackTraceElement top-trace))]
    (when cn
      (is (re-find (re-pattern (munge (namespace `foo))) cn))
      (is (not (re-find #"metabase.util.malli.fn\$validate" cn))))))

(deftest ^:parallel error-location-tests
  (tools.macro/macrolet [(check-error-location [expr]
                           `(let [e# (try ~expr
                                          nil
                                          (catch Exception ex# ex#))]
                              (is (some? e#) "Did not throw")
                              (when e#
                                (from-here? e#))))]
    (testing "Top stack trace is this namespace, not in validate"
      (testing "single arity input"
        (check-error-location (foo 1)))
      (testing "single arity output"
        (check-error-location (foo "good input")))
      (testing "multi arity input"
        (check-error-location (bar 1 2)))
      (testing "multi arity output"
        (check-error-location (bar "good input" 2)))
      (testing "var args input"
        (check-error-location (bar 1 2 3 4 5)))
      (testing "var args output"
        (check-error-location (bar "good input" 2 3 4 5))))
    (testing "sanity check-error-location that it works"
      (is (= :yes (works? "valid input"))))))

(deftest instrument-ns-test
  (doseq [mode ["test" "prod" "dev"]]
    (with-redefs [config/is-prod? (= mode "prod")
                  config/is-dev?  (= mode "dev")
                  config/is-test? (= mode "test")]
      (testing (str "In " mode)
        (testing (str "\na namespace without :instrument/always meta should " (if (= mode "prod") "" "not") " be skipped")
          (let [n (create-ns (symbol (mt/random-name)))]
            (if (= mode "prod")
              (is (false? (mu.fn/instrument-ns? n)))
              (is (true? (mu.fn/instrument-ns? n))))))
        (testing "\na namespace with :instrument/always meta should not be skipped"
          (let [n (doto ^clojure.lang.Namespace (create-ns (symbol (mt/random-name)))
                    (.resetMeta {:instrument/always true}))]
            (is (true? (mu.fn/instrument-ns? n)))))))))

(defn- eval-in-fresh-ns!
  "Evaluate `forms` in a new namespace with `ns-meta`, and return a map of the symbols in `syms` to their values.
  Instrumentation is decided when the macros expand, so the run mode has to be redefined around this call."
  [ns-meta forms syms]
  (let [n (doto ^clojure.lang.Namespace (create-ns (symbol (mt/random-name)))
            (.resetMeta ns-meta))]
    (binding [*ns* n]
      (refer-clojure)
      (require '[metabase.util.malli :as mu] '[metabase.util.malli.fn :as mu.fn])
      (doseq [form forms] (eval form)))
    (into {} (map (fn [sym] [sym @(ns-resolve n sym)])) syms)))

(def ^:private args-only-probes
  "One fn of each kind whose return value breaks its schema, and a `mu/defn` whose failures could leak the value
  through [[me/humanize]]: a `:map-of` key, and an `:error/fn` message built from the value."
  '[(mu/defn f :- :int [x :- :int] (str x))
    (mu/defn f2 :- :int ([x :- :int] (str x)) ([x :- :int _y :- :int] (str x)))
    (def anon (mu.fn/fn :- :int [x :- :int] (str x)))
    (defmulti mm (fn [k _x] k))
    (mu/defmethod mm :k :- :int [_k x :- :int] (str x))
    (mu/defn leaky [m :- [:map-of :keyword :int]
                    s :- [:string {:error/fn (fn [{:keys [value]} _] (str value " is bad"))}]]
      [m s])])

(deftest instrument-args-only-in-prod-test
  (with-redefs [config/is-prod? true
                config/is-dev?  false
                config/is-test? false]
    (testing "outside dev and test, a namespace with :instrument/args checks arguments only"
      (is (= :args-only (mu.fn/instrumentation (doto ^clojure.lang.Namespace (create-ns (symbol (mt/random-name)))
                                                 (.resetMeta {:instrument/args true})))))
      (let [{:syms [f f2 anon mm leaky]} (eval-in-fresh-ns! {:instrument/args true} args-only-probes
                                                            '[f f2 anon mm leaky])
            calls {"mu/defn"             #(f %)
                   "mu/defn, 2nd arity"  #(f2 % 1)
                   "mu.fn/fn"            #(anon %)
                   "mu/defmethod"        #(mm :k %)}]
        (doseq [[kind call] calls]
          (testing kind
            (testing "the return value is not checked"
              (is (= "1" (call 1))))
            (testing "by default, a failed argument check logs a warning without the value, and the call proceeds"
              (mt/with-log-messages-for-level [messages [metabase.util.malli.fn :warn]]
                (is (= "secret-value" (call "secret-value")))
                (is (some #(re-find #"Invalid input.* at schema paths" (str (:message %))) (messages)))
                (is (not-any? #(re-find #"secret-value" (str (:message %))) (messages)))))
            (testing "with MB_ARG_CHECK_FAILURES=throw, a failed argument check throws without the value"
              (with-redefs [mu.fn/throw-args-only-failures? true]
                (is (= "1" (call 1)) "the return value is still not checked, so its schema can't throw")
                (let [e (try (call "secret-value") nil (catch clojure.lang.ExceptionInfo e e))]
                  (is (=? {:type ::mu.fn/invalid-input} (ex-data e)))
                  (is (not (contains? (ex-data e) :value)))
                  (is (not (re-find #"secret-value" (ex-message e)))))))))
        (testing "nothing a caller sent reaches the message: not a :map-of key, not an :error/fn text built from the value"
          (with-redefs [mu.fn/throw-args-only-failures? true]
            (doseq [args [[{:SECRET-KEY "x"} "ok"] [{} :SECRET-SCALAR]]]
              (let [e (try (apply leaky args) nil (catch clojure.lang.ExceptionInfo e e))]
                (is (some? e))
                (is (not (re-find #"SECRET-KEY|SECRET-SCALAR" (pr-str [(ex-message e) (ex-data e)]))))))))))
    (testing "outside dev and test, a namespace without :instrument/args or :instrument/always is not instrumented"
      (is (nil? (mu.fn/instrumentation (create-ns (symbol (mt/random-name))))))
      (let [{:syms [f]} (eval-in-fresh-ns! {} args-only-probes '[f])]
        (is (= "not-an-int" (f "not-an-int"))))))
  (testing "in tests, :instrument/args changes nothing: arguments and the return value are checked, and failures throw"
    (let [{:syms [f mm]} (eval-in-fresh-ns! {:instrument/args true} args-only-probes '[f mm])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid output" (f 1)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid input" (f "x")))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid output" (mm :k 1))))))

(deftest ^:parallel instrumentation-can-be-omitted
  (testing "omission in macroexpansion"
    (testing "returns a simple fn*"
      (mt/with-dynamic-fn-redefs [mu.fn/instrument-ns? (constantly false)]
        (let [expansion (macroexpand `(mu.fn/fn :- :int [] "foo"))]
          (is (= '(fn* ([] "foo"))
                 expansion)))))
    (testing "returns an instrumented fn"
      (mt/with-dynamic-fn-redefs [mu.fn/instrument-ns? (constantly true)]
        (let [expansion (macroexpand `(mu.fn/fn :- :int [] "foo"))]
          (is (= '(let* [&f (clojure.core/fn [] "foo")])
                 (take 2 expansion)))))))
  (testing "by default, instrumented forms are emitted"
    (let [f (mu.fn/fn :- :int [] "schemas aren't checked if this is returned")]
      (try (f)
           (is false "(f) did not throw")
           (catch Exception e
             (is (=? {:type ::mu.fn/invalid-output} (ex-data e)))))))
  (testing "when instrument-ns? returns false, unvalidated form is emitted"
    (mt/with-dynamic-fn-redefs [mu.fn/instrument-ns? (constantly false)]
      ;; we have to use eval here because `mu.fn/fn` is expanded at _read_ time and we want to change the
      ;; expansion via [[mu.fn/instrument-ns?]]. So that's why we call eval here. Could definitely use some
      ;; macroexpansion tests as well.
      (let [f (eval `(mu.fn/fn :- :int [] "schemas aren't checked if this is returned"))]
        (try (f)
             (is (= "schemas aren't checked if this is returned"
                    (f)))
             (catch Exception _e
               (is false "it threw a schema error")))))))

(deftest ^:parallel pre-post-conditions-test-1-vanilla-pass-through
  (testing "plain :pre and :post pass through the macros"
    (testing "single arity"
      (let [expansion (macroexpand '(metabase.util.malli.fn/fn [{:keys [a]}]
                                      {:pre [(pos? a)] :post [(even? %)]}
                                      (* a 2)))]
        (is (=? '(let* [&f (clojure.core/fn [{:keys [a]}]
                             {:pre [(pos? a)] :post [(even? %)]}
                             (* a 2))
                        &input-schema-0-a [:maybe :map]])
                (take 2 expansion)))))
    (testing "multiple arity"
      (let [expansion (macroexpand '(metabase.util.malli.fn/fn
                                      ([{:keys [a]}]
                                       {:pre [(pos? a)] :post [(even? %)]}
                                       (* a 2))
                                      ([m k]
                                       {:pre [(map? m)] :post [(map? %)]}
                                       (update m k * 2))))]
        (is (=? '(let* [&f (clojure.core/fn
                             ([{:keys [a]}]
                              {:pre [(pos? a)] :post [(even? %)]}
                              (* a 2))
                             ([m k]
                              {:pre [(map? m)] :post [(map? %)]}
                              (update m k * 2)))
                        &input-schema-0-a [:maybe :map]])
                (take 2 expansion)))))))

(deftest ^:synchronized pre-post-conditions-test-2-include-test-variants
  (testing ":test/pre and :test/post conditions"
    (testing "single arity"
      (let [form '(metabase.util.malli.fn/fn [{:keys [a]}]
                    {:pre       [(pos? a)]
                     :post      [(even? %)]
                     :test/pre  [(int? a)]
                     :test/post [(int? %)]}
                    (* a 2))]
        (testing "are included in dev and test"
          (is (=? '(let* [&f (clojure.core/fn [{:keys [a]}]
                               {:pre  [(pos? a)
                                       (clojure.core/or (clojure.core/not metabase.util.malli.fn/*enforce*)
                                                        (int? a))]
                                :post [(even? %)
                                       (clojure.core/or (clojure.core/not metabase.util.malli.fn/*enforce*)
                                                        (int? %))]}
                               (* a 2))
                          &input-schema-0-a [:maybe :map]])
                  (take 2 (macroexpand form)))))
        (testing "are excluded in prod"
          (with-redefs [config/is-prod? true]
            (is (=? '(let* [&f (clojure.core/fn [{:keys [a]}]
                                 {:pre  [(pos? a)],
                                  :post [(even? %)]}
                                 (* a 2))
                            &input-schema-0-a [:maybe :map]])
                    (take 2 (macroexpand form))))))))
    (testing "multiple arity"
      (let [form '(metabase.util.malli.fn/fn
                    ([{:keys [a]}]
                     {:pre       [(pos? a)]
                      :post      [(even? %)]
                      :test/pre  [(int? a)]
                      :test/post [(int? %)]}
                     (* a 2))
                    ([m k]
                     {:pre       [(map? m)]
                      :post      [(map? %)]
                      :test/pre  [(some? k)]
                      :test/post [(contains? m k)]}
                     (update m k * 2)))]
        (testing "are included in dev and test"
          (is (=? '(let* [&f (clojure.core/fn
                               ([{:keys [a]}]
                                {:pre  [(pos? a)
                                        (clojure.core/or (clojure.core/not metabase.util.malli.fn/*enforce*)
                                                         (int? a))]
                                 :post [(even? %)
                                        (clojure.core/or (clojure.core/not metabase.util.malli.fn/*enforce*)
                                                         (int? %))]}
                                (* a 2))
                               ([m k]
                                {:pre  [(map? m)
                                        (clojure.core/or (clojure.core/not metabase.util.malli.fn/*enforce*)
                                                         (some? k))]
                                 :post [(map? %)
                                        (clojure.core/or (clojure.core/not metabase.util.malli.fn/*enforce*)
                                                         (contains? m k))]}
                                (update m k * 2)))
                          &input-schema-0-a [:maybe :map]])
                  (take 2 (macroexpand form)))))
        (testing "are excluded in prod"
          (with-redefs [config/is-prod? true]
            (is (=? '(let* [&f (clojure.core/fn
                                 ([{:keys [a]}]
                                  {:pre  [(pos? a)]
                                   :post [(even? %)]}
                                  (* a 2))
                                 ([m k]
                                  {:pre  [(map? m)]
                                   :post [(map? %)]}
                                  (update m k * 2)))
                            &input-schema-0-a [:maybe :map]])
                    (take 2 (macroexpand form))))))))))
