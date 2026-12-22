(ns metabase.api.macros-test
  (:require
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.api.macros :as api.macros]
   [metabase.global-system.mutable-component :as mc]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.util.malli.decoder :as mu.decoder]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.secret :as u.secret]))

(set! *warn-on-reflection* true)

(deftest ^:parallel parse-args-test
  (are [args expected] (= expected
                          (#'api.macros/parse-args args))
    '(:post "/move"
            "Moves a number of Cards to a single collection or dashboard."
            [_route-params
             _query-params]
            (neat))
    '{:method :post
      :route {:path "/move"}
      :docstr "Moves a number of Cards to a single collection or dashboard."
      :params {:route {:binding _route-params, :schema [:map {:closed true}]}
               :query {:binding _query-params, :schema [:map {:closed true}]}}
      :body [(neat)]}

    '(:post "/move"
            "Moves a number of Cards to a single collection or dashboard."
            [_route-params
             _query-params
             {:keys [card_ids], :as body} :- [:map
                                              [:card_ids [:sequential ms/PositiveInt]]]
             request :- [:map
                         [:form-params :map]]]
            (neat))
    '{:method :post
      :route {:path "/move"}
      :docstr "Moves a number of Cards to a single collection or dashboard."
      :params {:route   {:binding _route-params, :schema [:map {:closed true}]}
               :query   {:binding _query-params, :schema [:map {:closed true}]}
               :body    {:binding {:keys [card_ids], :as body}
                         :schema [:map [:card_ids [:sequential ms/PositiveInt]]]}
               :request {:binding request
                         :schema [:map [:form-params :map]]}}
      :body [(neat)]}

    ;; async
    '(:post "/move"
            [_route-params
             _query-params
             {:keys [card_ids], :as body} :- :map
             _request
             respond
             raise]
            (try
              (respond (wow))
              (catch Throwable e
                (raise e))))
    '{:method :post
      :route  {:path "/move"}
      :params {:route   {:binding _route-params, :schema [:map {:closed true}]}
               :query   {:binding _query-params, :schema [:map {:closed true}]}
               :body    {:binding {:keys [card_ids], :as body}, :schema :map}
               :request {:binding _request}
               :respond {:binding respond}
               :raise   {:binding raise}}
      :body [(try
               (respond (wow))
               (catch Throwable e (raise e)))]}))

(mr/def ::id pos-int?)

(def RouteParams
  [:map
   [:id [:string {:api/regex #"[abc]{4}"}]]])

(deftest ^:parallel parse-args-regexes-test
  (are [args expected] (=? expected
                           (binding [*ns* (the-ns 'metabase.api.macros-test)]
                             (#'api.macros/parse-args args)))
    '(:post "/move/:id"
            [{:keys [id]} :- [:map
                              [:id pos-int?]]]
            (neat))
    {:route {:path "/move/:id", :regexes {"id" #"[0-9]+"}}}

    '(:post "/move/:id"
            [{:keys [id]} :- [:map
                              [:id uuid?]]]
            (neat))
    {:route {:path "/move/:id", :regexes {"id" #"[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"}}}

    '(:post "/move/:id"
            [{:keys [id]} :- [:map
                              [:id ::id]]]
            (neat))
    {:route {:path "/move/:id", :regexes {"id" #"[0-9]+"}}}

    '(:post "/move/:id"
            [{:keys [id]} :- RouteParams]
            (neat))
    {:route {:path "/move/:id", :regexes {"id" #"[abc]{4}"}}}))

(deftest ^:parallel multipart-tempfile-cleanup-on-throw-test
  (testing "tempfiles are deleted when the handler throws, e.g. on a param validation 400"
    (let [file-1  (java.io.File/createTempFile "cleanup-test" nil)
          file-2  (java.io.File/createTempFile "cleanup-test" nil)
          request {:multipart-params {"file"     {:filename "a.csv", :tempfile file-1}
                                      ;; duplicate part names arrive as a vector of values
                                      "sneaky"   [{:filename "b.csv", :tempfile file-2}]
                                      "some_id"  "123"}}
          handler (api.macros/wrap-multipart-tempfile-cleanup
                   (fn [_request]
                     (throw (ex-info "Invalid request" {:status-code 400}))))]
      (is (thrown-with-msg? Exception #"Invalid request" (handler request)))
      (is (not (.exists file-1)))
      (is (not (.exists file-2))))))

(deftest ^:parallel multipart-tempfile-cleanup-on-raise-test
  (testing "async arity: tempfiles are deleted when the handler raises"
    (let [file    (java.io.File/createTempFile "cleanup-test" nil)
          request {:multipart-params {"file" {:filename "a.csv", :tempfile file}}}
          raised  (atom nil)
          handler (api.macros/wrap-multipart-tempfile-cleanup
                   (fn [_request _respond raise]
                     (raise (ex-info "Invalid request" {:status-code 400}))))]
      (handler request
               (fn [_response] (is false "respond should not be called"))
               (fn [e] (reset! raised e)))
      (is (some? @raised))
      (is (not (.exists file))))))

(deftest ^:parallel multipart-tempfile-preserved-on-success-test
  (testing "tempfiles are left alone when the handler completes (it owns and deletes what it consumes)"
    (let [file    (java.io.File/createTempFile "cleanup-test" nil)
          request {:multipart-params {"file" {:filename "a.csv", :tempfile file}}}
          handler (api.macros/wrap-multipart-tempfile-cleanup (fn [_request] :ok))]
      (try
        (is (= :ok (handler request)))
        (is (.exists file))
        (finally (.delete file))))))

(deftest ^:parallel parse-args-metadata-test
  (testing "metadata map is parsed correctly"
    (are [args expected] (= expected
                            (#'api.macros/parse-args args))
      '(:get "/test"
             "A test endpoint."
             {:deprecated "0.57.0"}
             []
             (test))
      '{:method :get
        :route {:path "/test"}
        :docstr "A test endpoint."
        :metadata {:deprecated "0.57.0"}
        :params {}
        :body [(test)]}

      '(:get "/test"
             {:multipart true}
             []
             (test))
      '{:method :get
        :route {:path "/test"}
        :metadata {:multipart true}
        :params {}
        :body [(test)]}

      '(:post "/test"
              "Deprecated endpoint."
              {:deprecated "0.50.0", :multipart true}
              [_route-params
               _query-params]
              (test))
      '{:method :post
        :route {:path "/test"}
        :docstr "Deprecated endpoint."
        :metadata {:deprecated "0.50.0", :multipart true}
        :params {:route {:binding _route-params, :schema [:map {:closed true}]}
                 :query {:binding _query-params, :schema [:map {:closed true}]}}
        :body [(test)]})))

(deftest ^:parallel parse-args-misplaced-response-schema-test
  (testing "a response schema after the params is rejected instead of being dropped into the body"
    (is (thrown-with-msg? Exception #"response schema must come right after the route"
                          (#'api.macros/parse-args '(:get "/test" "A test endpoint." [] :- [:vector :string] (test)))))))

(deftest ^:parallel decode-strips-undeclared-keys-test
  (testing "request decoding drops keys the schema does not name, so an open map cannot carry values downstream"
    (are [schema value expected] (= expected
                                    ((mu.decoder/decoder schema) value))
      [:map [:a {:optional true} :int]]
      {:a 1, :b 2}
      {:a 1}

      ;; a closed map is stripped, not rejected: stripping happens during decoding, so by the time the schema
      ;; validates the value the undeclared key is already gone and the request is served rather than 400ed
      [:map {:closed true} [:a {:optional true} :int]]
      {:a 1, :b 2}
      {:a 1}

      ;; `{:closed false}` opts out, for the values we deliberately pass through as they arrived -- a query, viz
      ;; settings, database details, a settings bag. See the open maps in [[metabase.util.malli.schema]].
      [:map {:closed false} [:a {:optional true} :int]]
      {:a 1, :b 2}
      {:a 1, :b 2}

      ;; stripping recurses: an undeclared key nested inside a declared one goes too
      [:map [:a [:map {:closed true} [:b {:optional true} :int]]]]
      {:a {:b 1, :c 2}}
      {:a {:b 1}}

      ;; ...through registry schemas too: a parameter's `:options` only keep the options this version knows
      ::lib.schema.parameter/parameter
      {:type :string/contains, :value ["A"], :options {:case-sensitive false, :lib/uuid "not-yours"}}
      {:type :string/contains, :value ["A"], :options {:case-sensitive false}})))

(deftest ^:parallel route-template-test
  (testing "the route template is the accumulated prefix plus the endpoint's declared path"
    (are [prefix path expected] (= expected
                                   (#'api.macros/route-template prefix path))
      "/api/card" "/:id"                      "/api/card/:id"
      "/api/card" "/:id/query/:export-format" "/api/card/:id/query/:export-format"
      ;; a `"/"` endpoint is the prefix itself -- no meaningless trailing slash
      "/api/card" "/"                         "/api/card"
      ;; no prefix at all (an endpoint handler used on its own)
      nil         "/:id"                      "/:id"
      ""          "/:id"                      "/:id"
      nil         "/"                         "/"
      ""          "/"                         "/")))

(defn- specific-errors [schema params]
  (try
    (api.macros/decode-and-validate-params :body schema params)
    nil
    (catch clojure.lang.ExceptionInfo e
      (:specific-errors (ex-data e)))))

(deftest ^:parallel valid-password-decodes-to-secret-test
  (testing "request decoding wraps a `ms/ValidPassword` in a secret"
    (let [{:keys [password]} (api.macros/decode-and-validate-params :body
                                                                    [:map [:password ms/ValidPassword]]
                                                                    {:password "Xq7-unique-Zeb9-2026"})]
      (is (u.secret/secret? password))
      (is (= "Xq7-unique-Zeb9-2026" (u.secret/expose password))))))

(deftest ^:parallel valid-password-specific-errors-redact-value-test
  (testing "`:specific-errors` for a `ms/ValidPassword` show a rejected password redacted"
    (are [schema params expected] (= expected (specific-errors schema params))
      [:map {:closed true} [:password ms/ValidPassword]]
      {:password "password9"}
      {:password ["valid password that is not too common, received: \"<< REDACTED SECRET >>\""]}

      ;; only a string is wrapped, and anything else is not a password
      [:map {:closed true} [:password ms/ValidPassword]]
      {:password 12345}
      {:password ["valid password that is not too common, received: 12345"]}

      [:map {:closed true} [:password ms/ValidPassword]]
      {}
      {:password ["missing required key, received: nil"]}

      ;; nested in a sequence
      [:map [:users [:sequential [:map [:password ms/ValidPassword]]]]]
      {:users [{:password "password9"}]}
      {:users [{:password ["valid password that is not too common, received: \"<< REDACTED SECRET >>\""]}]}

      ;; an enclosing schema's error echoes the whole value
      [:and
       [:map [:password ms/ValidPassword] [:confirm :string]]
       [:fn {:error/message "passwords must match"} (constantly false)]]
      {:password "Xq7-unique-Zeb9-2026", :confirm "x"}
      ["passwords must match, received: {:password \"<< REDACTED SECRET >>\", :confirm \"x\"}"])))

(defn- define-endpoint!
  "Define a GET endpoint for `route` with `metadata` in `nmspace`, as an [[api.macros/defendpoint]] form in that
  namespace does. A second definition of the same route replaces the first."
  [nmspace route metadata]
  (binding [*ns* nmspace]
    (eval `(api.macros/defendpoint :get ~route "A test endpoint." ~metadata [] {:ok true}))))

(deftest endpoint-scopes-follow-the-endpoints-test
  (testing "BOT-3028: `metabase.api-scope.core/endpoint-scopes` holds a scope only while an endpoint declares it"
    (let [ns-symbol       (symbol (str "metabase.api.macros-test.scratch-" (random-uuid)))
          other-ns-symbol (symbol (str ns-symbol "-other"))
          nmspace         (create-ns ns-symbol)
          other-nmspace   (create-ns other-ns-symbol)]
      (try
        ;; an empty registry that only this thread sees
        (mc/with-bindings {@#'api-scope/endpoint-scopes-component {}}
          (define-endpoint! nmspace "/a" {:scope "test:shared"})
          (define-endpoint! nmspace "/b" {:scope "test:shared"})
          (define-endpoint! nmspace "/c" {:scope "test:alone"})
          (define-endpoint! nmspace "/d" {})
          (define-endpoint! other-nmspace "/e" {:scope "test:both-namespaces"})
          (is (= #{"test:shared" "test:alone" "test:both-namespaces"}
                 (api-scope/endpoint-scopes)))
          (testing "two endpoints share a scope and one of them stops declaring it: the scope stays"
            (define-endpoint! nmspace "/a" {})
            (is (= #{"test:shared" "test:alone" "test:both-namespaces"}
                   (api-scope/endpoint-scopes))))
          (testing "the last endpoint that declares a scope is defined again with another scope"
            (define-endpoint! nmspace "/b" {:scope "test:both-namespaces"})
            (is (= #{"test:alone" "test:both-namespaces"}
                   (api-scope/endpoint-scopes))))
          (testing "the last endpoint that declares a scope is defined again without a scope"
            (define-endpoint! nmspace "/c" {})
            (is (= [nil "test:both-namespaces" nil nil]
                   (map #(get-in % [:form :metadata :scope]) (vals (api.macros/ns-routes nmspace)))))
            (is (= #{"test:both-namespaces"}
                   (api-scope/endpoint-scopes))))
          (testing "the routes of a namespace are reset: a scope that another namespace declares stays"
            (api.macros/reset-ns-routes! nmspace)
            (is (= {} (api.macros/ns-routes nmspace)))
            (is (= #{"test:both-namespaces"}
                   (api-scope/endpoint-scopes))))
          (testing "the routes of the last namespace that declares a scope are reset"
            (api.macros/reset-ns-routes! other-nmspace)
            (is (= #{} (api-scope/endpoint-scopes)))))
        (finally
          (remove-ns ns-symbol)
          (remove-ns other-ns-symbol))))))

(defn- dispatch
  "The response of the handler of `nmspace` to a GET request for `uri`, or nil when no route matches."
  [nmspace uri]
  (let [response (promise)]
    ((api.macros/ns-handler nmspace) {:request-method :get, :uri uri} response #(throw %))
    (deref response 10000 ::timeout)))

(deftest reset-ns-routes-stops-dispatch-test
  (testing (str "BOT-3028: after `reset-ns-routes!` the handler of the namespace serves no route. So the handler, the "
                "route table and the endpoint scopes agree.")
    (let [ns-symbol (symbol (str "metabase.api.macros-test.scratch-" (random-uuid)))
          nmspace   (create-ns ns-symbol)]
      (try
        ;; an empty registry that only this thread sees
        (mc/with-bindings {@#'api-scope/endpoint-scopes-component {}}
          (testing "a namespace with no endpoints is reset"
            (api.macros/reset-ns-routes! nmspace)
            (is (nil? (dispatch nmspace "/thing"))))
          (define-endpoint! nmspace "/thing" {:scope "test:thing"})
          (is (=? {:status 200, :body {:ok true}} (dispatch nmspace "/thing")))
          (is (= #{"test:thing"} (api-scope/endpoint-scopes)))
          (testing "the routes are reset"
            (api.macros/reset-ns-routes! nmspace)
            (is (= {} (api.macros/ns-routes nmspace)))
            (is (= #{} (api-scope/endpoint-scopes)))
            (is (nil? (dispatch nmspace "/thing"))))
          (testing "the endpoint is defined again"
            (define-endpoint! nmspace "/thing" {:scope "test:thing"})
            (is (=? {:status 200, :body {:ok true}} (dispatch nmspace "/thing")))
            (is (= #{"test:thing"} (api-scope/endpoint-scopes)))))
        (finally
          (remove-ns ns-symbol))))))
