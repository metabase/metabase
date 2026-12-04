(ns metabase-enterprise.http-request.render-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-request.render :as render]
   [metabase.lib.core :as lib]
   [metabase.util.json :as json]
   [ring.util.codec :as codec])
  (:import
   (clojure.lang ExceptionInfo)
   (java.net URI)
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(def ^:private base-ctx
  {:params  {}
   :user    {"id" 7 "email" "ada@example.com" "groups" ["Admins" "Sales"]}
   :env     {"base" "http://h:4600"}
   :secrets {"token" "t+k/n"}
   :request {"id" "req-1"}
   :app     {"slug" "crm" "entity_id" "app-eid"}
   :action  {"entity_id" "action-eid"}
   :config  {"path" "x/y"}})

(defn- render
  "Renders `request` with `params`, in [[base-ctx]] with the parts `ctx` holds in place of its own."
  ([request params]
   (render request params {}))
  ([request params ctx]
   (render/render-request request (merge base-ctx ctx {:params params}))))

(defn- body-string [rendered]
  (some-> ^bytes (:body-bytes rendered) (String. StandardCharsets/UTF_8)))

(defn- render-error
  "The error [[render]] throws with `args`, or nil when it renders."
  [& args]
  (try
    (apply render args)
    nil
    (catch ExceptionInfo e
      e)))

(defn- error-data
  "The ex-data of the error [[render]] throws with `args`, or nil when it renders."
  [& args]
  (ex-data (apply render-error args)))

(defn- error-code [& args]
  (:error-code (apply error-data args)))

(deftest ^:parallel url-encodes-params-not-env-test
  (doseq [[url params expected]
          [["{{env.base}}/deals/{{params.id}}"             {"id" "a/b c"} "http://h:4600/deals/a%2Fb%20c"]
           ["{{env.base}}/u/{{user.email}}/{{request.id}}" {}             "http://h:4600/u/ada%40example.com/req-1"]
           ["{{env.base}}/c/{{config.path}}"               {}             "http://h:4600/c/x%2Fy"]
           ["{{env.base}}/p?n={{params.n}}"                {"n" "1+1"}    "http://h:4600/p?n=1%2B1"]
           ["{{env.base}}/s?key={{secrets.token}}"         {}             "http://h:4600/s?key=t+k/n"]]]
    (testing url
      (is (= expected (:url (render {:method "GET" :url url} params)))))))

(deftest ^:parallel whole-value-keeps-type-test
  (let [json-body #(render {:method "POST" :url "https://h/x" :body {:type "json" :content %}} {"d" 20 "ok" true})]
    (is (= "{\"d\":20}" (body-string (json-body {"d" "{{params.d}}"}))))
    (is (= {"ok" true "id" 7 "mixed" "d=20" "literal" 1.5}
           (json/decode (body-string (json-body {"ok"      "{{params.ok}}"
                                                 "id"      "{{user.id}}"
                                                 "mixed"   "d={{params.d}}"
                                                 "literal" 1.5})))))))

(deftest ^:parallel missing-optional-drops-key-test
  (let [templates {"a" "{{params.a}}" "b" "{{params.b}}"}
        rendered  #(render {:method  "POST"
                            :url     "https://h/x"
                            :query   templates
                            :headers templates
                            :body    {:type % :content templates}}
                           {"a" 1})]
    (testing "json"
      (is (= {"a" 1} (json/decode (body-string (rendered "json")))))
      (is (= {"outer" {} "list" [1]}
             (json/decode (body-string (render {:method "POST"
                                                :url    "https://h/x"
                                                :body   {:type    "json"
                                                         :content {"outer" {"b" "{{params.b}}"}
                                                                   "list"  ["{{params.a}}" "{{params.b}}"]}}}
                                               {"a" 1}))))))
    (testing "query"
      (is (= "https://h/x?a=1" (:url (rendered "json")))))
    (testing "form"
      (is (= "a=1" (body-string (rendered "form")))))
    (testing "headers"
      (is (= {"a" "1"} (:headers (rendered "json")))))
    (testing "a query whose every key is dropped adds no ?"
      (is (= "https://h/x" (:url (render {:method "GET" :url "https://h/x" :query {"b" "{{params.b}}"}} {})))))))

(deftest ^:parallel optional-block-test
  (let [request {:method "POST"
                 :url    "https://h/x"
                 :body   {:type "text" :content "count={{params.c}}[[ note={{params.n}}]]"}}]
    (is (= "count=3" (body-string (render request {"c" 3}))))
    (is (= "count=3 note=hi" (body-string (render request {"c" 3 "n" "hi"})))))
  (testing "in the URL"
    (is (= "https://h/x?count=3"
           (:url (render {:method "GET" :url "https://h/x?count={{params.c}}[[&note={{params.n}}]]"} {"c" 3}))))))

(deftest ^:parallel missing-values-test
  (testing "a parameter outside an optional block"
    (is (= {:status-code 400 :error-code "invalid-parameters" :errors {"id" "This value is required."}}
           (error-data {:method "GET" :url "https://h/deals/{{params.id}}"} {}))))
  (testing "an env value or secret that isn't set, even in an optional block"
    (doseq [url ["https://h/x?k={{secrets.other}}" "{{env.other}}/x" "https://h/x[[?k={{secrets.other}}]]"]]
      (testing url
        (is (= {:status-code 400 :error-code "not-configured"}
               (select-keys (error-data {:method "GET" :url url} {}) [:status-code :error-code]))))))
  (testing "an unknown placeholder"
    (doseq [url ["https://h/{{deal_id}}" "https://h/{{foo.x}}" "https://h/{{user.password}}" "https://h/{{params.}}"]]
      (testing url
        (is (= "invalid-parameters" (error-code {:method "GET" :url url} {"deal_id" 1})))))))

(deftest ^:parallel single-pass-test
  (let [rendered (render {:method  "POST"
                          :url     "https://h/n/{{params.v}}"
                          :headers {"X-V" "{{params.v}}"}
                          :body    {:type "json" :content {"v" "{{params.v}}"}}}
                         {"v" "{{secrets.token}}"})]
    (is (= "https://h/n/%7B%7Bsecrets.token%7D%7D" (:url rendered)))
    (is (= {"X-V" "{{secrets.token}}"} (:headers rendered)))
    (is (= {"v" "{{secrets.token}}"} (json/decode (body-string rendered))))
    (is (= #{} (:secret-names rendered)))))

(deftest ^:parallel header-crlf-refused-test
  (doseq [template ["{{params.v}}" "note: {{params.v}}"]
          v        ["a\r\nX-Evil: 1" "a\nb" "a\rb"]]
    (testing [template v]
      (is (= {:status-code 400 :error-code "invalid-parameters"}
             (select-keys (error-data {:method "GET" :url "https://h/x" :headers {"X-Note" template}} {"v" v})
                          [:status-code :error-code]))))))

(deftest ^:parallel header-name-must-be-token-test
  (testing "a header name that isn't an RFC 9110 token is refused, whether or not its value is set"
    (doseq [header-name ["X-A\r\nHost" "Host " "" "X A" "X:A"]
            template    ["{{params.v}}" "fixed"]]
      (testing [header-name template]
        (is (= {:status-code 400 :error-code "invalid-parameters"}
               (select-keys (error-data {:method "GET" :url "https://h/x" :headers {header-name template}} {})
                            [:status-code :error-code]))))))
  (testing "a token name is kept"
    (is (= {"X-Api-Key" "k"}
           (:headers (render {:method "GET" :url "https://h/x" :headers {"X-Api-Key" "{{params.v}}"}} {"v" "k"}))))))

(deftest ^:parallel dot-segment-refused-test
  (let [request {:method "GET" :url "{{env.base}}/deals/{{params.id}}/notes"}]
    (doseq [id [".." "." "../admin" "..\\admin"]]
      (testing id
        (is (= "invalid-parameters" (error-code request {"id" id})))))
    (testing "dots inside a segment are kept"
      (doseq [id ["a..b" "..." ".x"]]
        (is (= (str "http://h:4600/deals/" id "/notes") (:url (render request {"id" id}))))))))

(deftest ^:parallel get-with-body-refused-test
  (is (= "invalid-parameters"
         (error-code {:method "GET" :url "https://h/x" :body {:type "json" :content {}}} {})))
  (testing "type none is no body"
    (is (nil? (:body-bytes (render {:method "GET" :url "https://h/x" :body {:type "none"}} {})))))
  (testing "DELETE may have a body"
    (is (= "{}" (body-string (render {:method "DELETE" :url "https://h/x" :body {:type "json" :content {}}} {}))))))

(deftest ^:parallel form-and-text-bodies-test
  (testing "form: url-encoded, a list repeats its key"
    (let [rendered (render {:method "POST"
                            :url    "https://h/x"
                            :body   {:type "form" :content {"q" "a b&c" "tag" "{{params.tags}}"}}}
                           {"tags" ["x" "y"]})]
      (is (= "q=a+b%26c&tag=x&tag=y" (body-string rendered)))
      (is (= "application/x-www-form-urlencoded" (:content-type rendered)))))
  (testing "text: raw"
    (let [rendered (render {:method "POST" :url "https://h/x" :body {:type "text" :content "a b&c={{params.v}}"}}
                           {"v" "<1 + 1>"})]
      (is (= "a b&c=<1 + 1>" (body-string rendered)))
      (is (= "text/plain; charset=utf-8" (:content-type rendered)))))
  (testing "json"
    (is (= "application/json"
           (:content-type (render {:method "POST" :url "https://h/x" :body {:type "json" :content {}}} {})))))
  (testing "none: no body and no Content-Type"
    (is (= {:method :post :body-bytes nil :content-type nil}
           (select-keys (render {:method "POST" :url "https://h/x"} {}) [:method :body-bytes :content-type]))))
  (testing "a Content-Type header sets it"
    (let [rendered (render {:method  "POST"
                            :url     "https://h/x"
                            :headers {"content-type" "application/vnd.api+json" "X-A" "1"}
                            :body    {:type "json" :content {}}}
                           {})]
      (is (= "application/vnd.api+json" (:content-type rendered)))
      (is (= {"X-A" "1"} (:headers rendered))))))

(def ^:private graphql-query
  "A GraphQL query holding what a template would read: `[[String!]!]`, `}}}`, `{{` in a string literal, `\\{{` and an
  apostrophe."
  (str "query Issues($team: String!, $first: Int, $labels: [[String!]!]) {\n"
       "  # don't read \\{{ as an escape\n"
       "  issues(team: $team, first: $first, labels: $labels) {nodes {title note(default: \"{{ draft\")}}}"))

(deftest ^:parallel graphql-body-test
  (let [graphql  (fn [body]
                   (render {:method "POST" :url "https://h/graphql" :body (assoc body :type "graphql")}
                           {"team" "ENG" "first" 5}))
        rendered (graphql {:query     graphql-query
                           :variables {"team" "{{params.team}}" "first" "{{params.first}}" "after" "{{params.after}}"}})]
    (testing "the query is sent as written, and the variables are filled in as a json body's content is"
      (is (= {"query" graphql-query "variables" {"team" "ENG" "first" 5}}
             (json/decode (body-string rendered)))))
    (testing "as JSON"
      (is (= "application/json" (:content-type rendered))))
    (testing "without variables, the body has none"
      (is (= {"query" graphql-query}
             (json/decode (body-string (graphql {:query graphql-query}))))))))

(deftest ^:parallel graphql-query-placeholder-test
  (let [errors (fn [query]
                 (render/request-template-errors {:method "POST"
                                                  :url    "https://h/graphql"
                                                  :body   {:type "graphql" :query query}}))]
    (testing "a query that names a placeholder of a known namespace is refused"
      (doseq [[query refused?] [["{{params.x}}"                     true]
                                ["{{ params.x }}"                   true]
                                ["{{user.email}}"                   true]
                                ["{{env.base}}"                     true]
                                ["{{secrets.token}}"                true]
                                ["{{request.id}}"                   true]
                                ["{{app.slug}}"                     true]
                                ["{{action.entity_id}}"             true]
                                ["{{config.team}}"                  true]
                                ["{{{params.x}}}"                   true]
                                ["\\{{params.x}}"                   true]
                                ["[[{{params.x}}]]"                 true]
                                ["{ a(b: \"{{params.x}}\") }"       true]
                                ["{{params.x"                       false]
                                ["{{x}}"                            false]
                                ["{{params}}"                       false]
                                ["{{Params.x}}"                     false]
                                ["{{paramsx.y}}"                    false]
                                ["{{foo.x}}"                        false]
                                ["{{\"a\": 1}}"                     false]
                                ["{params.x}"                       false]
                                ["$params.x"                        false]
                                ["{ a(labels: [[String!]!]) }}}"    false]
                                [graphql-query                      false]]]
        (testing (pr-str query)
          (is (= refused? (contains? (errors query) [:body :query]))))))
    (testing "the message says to pass values through variables"
      (is (re-find #"variables" (get (errors "{ a(b: \"{{params.x}}\") }") [:body :query]))))
    (testing "render-request refuses it too"
      (is (= "invalid-parameters"
             (error-code {:method "POST" :url "https://h/graphql" :body {:type "graphql" :query "{{params.x}}"}}
                         {"x" 1}))))))

(def ^:private graphql-writes-cases
  "Whether each GraphQL query writes, as [[render/graphql-writes?]] says."
  [;; an operation that writes, wherever it comes
   ["mutation M { a }"                                                 true]
   ["# reads\n  mutation { a }"                                        true]
   ["fragment F on Issue { id } mutation { issueCreate { ...F } }"     true]
   ["query Q { a } mutation W { b }"                                   true]
   ["subscription { s }"                                               true]
   ["mutation"                                                         true]
   ["query Q { a },mutation { b }"                                     true]
   ["query Q { a }\r# x\rmutation { b }"                               true]
   ["query Q { a(b: \"\\\"\") } mutation { b }"                        true]
   ["query Q { a(b: \"\"\"x \\\"\"\" y\"\"\") } mutation { b }"        true]
   ;; the false positive: a definition, variable or type named exactly that
   ["query Q($mutation: Int) { a }"                                    true]
   ;; reads: the word below depth 0, in a string or a comment, or part of a longer name, or in another case
   ["query Q { issue(note: \"mutation\") { id } }"                     false]
   ["{ mutationLog { id } }"                                           false]
   ["query Q { issue(note: \"\"\"mutation\"\"\") { id } }"             false]
   ["query Q { a } # mutation"                                         false]
   ["{ a }"                                                            false]
   ["query mutationLog { a }"                                          false]
   ["query Mutation { a }"                                             false]
   ["query Q { a } fragment mutationFields on M { b }"                 false]
   ["query Q($n: String = \"mutation\") { a }"                         false]
   ["query Q($n: String = \"\"\"mutation\"\"\") { a }"                 false]
   ["query Q($n: String = \"a \\\" mutation\") { a }"                  false]
   ["query Q($n: String = \"\"\"a \\\"\"\" mutation\"\"\") { a }"      false]
   ;; a brace in a string or a comment doesn't close the operation
   ["{ a(b: \"}\") mutation }"                                         false]
   ["{ a # }\n mutation }"                                             false]
   [graphql-query                                                      false]])

(deftest ^:parallel graphql-writes-cases-test
  (doseq [[query writes?] graphql-writes-cases]
    (testing (pr-str query)
      (is (= writes? (render/graphql-writes? query))))))

(deftest ^:parallel query-merge-test
  (doseq [[url query expected]
          [["https://h/search?v=2" {"q" "{{params.q}}"} "https://h/search?v=2&q=a+b"]
           ["https://h/search"     {"q" "{{params.q}}"} "https://h/search?q=a+b"]
           ["https://h/search?v=2" {}                   "https://h/search?v=2"]
           ["https://h/search"     {}                   "https://h/search"]
           ["https://h/search"     nil                  "https://h/search"]]]
    (testing [url query]
      (is (= expected (:url (render {:method "POST" :url url :query query} {"q" "a b"})))))))

(deftest ^:parallel fragment-does-not-swallow-query-test
  (testing "the query entries go before a fragment, which the client doesn't send, so the upstream gets them"
    (doseq [[url expected raw-query] [["https://h.example/x#frag"     "https://h.example/x?a=1#frag"     "a=1"]
                                      ["https://h.example/x?v=2#frag" "https://h.example/x?v=2&a=1#frag" "v=2&a=1"]
                                      ["https://h.example/x#frag?b=2" "https://h.example/x?a=1#frag?b=2" "a=1"]]]
      (testing url
        (let [rendered (:url (render {:method "GET" :url url :query {"a" "{{params.v}}"}} {"v" "1"}))]
          (is (= expected rendered))
          (is (= raw-query (.getRawQuery (URI. ^String rendered)))))))))

(deftest ^:parallel list-values-test
  (let [rendered (render {:method  "POST"
                          :url     "https://h/g/{{user.groups}}"
                          :headers {"X-Groups" "groups={{user.groups}}"}
                          :query   {"g" "{{user.groups}}"}
                          :body    {:type "json" :content {"groups" "{{user.groups}}" "joined" "{{user.groups}};"}}}
                         {})]
    (is (= "https://h/g/Admins%2CSales?g=Admins&g=Sales" (:url rendered)))
    (is (= {"X-Groups" "groups=Admins,Sales"} (:headers rendered)))
    (is (= {"groups" ["Admins" "Sales"] "joined" "Admins,Sales;"} (json/decode (body-string rendered))))))

(deftest ^:parallel unicode-test
  (let [v        "Zoë ✓"
        rendered (render {:method "POST"
                          :url    "https://h/p/{{params.v}}"
                          :query  {"q" "{{params.v}}"}
                          :body   {:type "json" :content {"v" "{{params.v}}"}}}
                         {"v" v})
        form     (render {:method "POST" :url "https://h/p" :body {:type "form" :content {"v" "{{params.v}}"}}} {"v" v})
        uri      (URI. (:url rendered))]
    (is (= "https://h/p/Zo%C3%AB%20%E2%9C%93?q=Zo%C3%AB+%E2%9C%93" (:url rendered)))
    (testing "path"
      (is (= "/p/Zoë ✓" (.getPath uri))))
    (testing "query"
      (is (= {"q" v} (codec/form-decode (.getRawQuery uri)))))
    (testing "json"
      (is (= {"v" v} (json/decode (body-string rendered)))))
    (testing "form"
      (is (= {"v" v} (codec/form-decode (body-string form)))))))

(deftest ^:parallel url-checked-at-render-test
  (doseq [[url ctx-env] [["{{env.base}}/x"            {"base" "file:///etc/passwd"}]
                         ["ftp://h/x"                 {}]
                         ["{{env.base}}/x"            {"base" "http://h 1"}]
                         ["https:///x"                {}]
                         ["https://{{params.host}}/x" {}]]]
    (testing url
      (is (= "invalid-parameters" (error-code {:method "GET" :url url} {"host" "h"} {:env ctx-env}))))))

(deftest ^:parallel underscore-host-test
  (testing "a host with an underscore, as a Docker service name has, renders though `URI` reads no host from it"
    (is (= "http://crm_backend:4600/deals/7"
           (:url (render {:method "GET" :url "http://crm_backend:4600/deals/{{params.id}}"} {"id" 7}))))
    (is (= "http://crm_backend:4600/deals"
           (:url (render/render-request {:method "GET" :url "{{env.base}}/deals"}
                                        (assoc base-ctx :env {"base" "http://crm_backend:4600"}))))))
  (testing "an authority that is not a host and port is still refused"
    (doseq [url ["http://a@b@c/x" "http://crm_backend:4600:1/x" "http://crm_backend:46a/x" "http://crm%5Fbackend/x"]]
      (testing url
        (is (= "invalid-parameters" (error-code {:method "GET" :url url} {})))))))

(deftest ^:parallel values-in-rendered-host-refused-test
  (testing "an env value holding part of the scheme can't hand the host to a parameter"
    (doseq [[url env] [["{{env.scheme}}//{{params.host}}/x" {"scheme" "https:"}]
                       ["{{env.a}}/{{params.b}}/x"          {"a" "https:/"}]]]
      (testing url
        (is (render/host-placeholders-ok? {:url url}))
        (is (= {:status-code 400 :error-code "invalid-parameters"}
               (select-keys (error-data {:method "GET" :url url} {"host" "evil" "b" "evil"} {:env env})
                            [:status-code :error-code]))))))
  (testing "values after the host render"
    (doseq [[url params expected]
            [["https://api.example.com?q={{params.q}}" {"q" "a"}  "https://api.example.com?q=a"]
             ["{{env.base}}?q={{params.q}}"            {"q" "a"}  "http://h:4600?q=a"]
             ["{{env.base}}[[/{{params.id}}]]"         {"id" "7"} "http://h:4600/7"]
             ["{{env.base}}[[/{{params.id}}]]"         {}         "http://h:4600"]]]
      (testing [url params]
        (is (= expected (:url (render {:method "GET" :url url} params))))))))

(deftest ^:parallel invalid-url-message-leaves-out-secrets-test
  (let [e (render-error {:method "GET" :url "https://h/x?key={{secrets.token}}"} {}
                        {:secrets {"token" "s3cr3t value"}})]
    (is (= "invalid-parameters" (:error-code (ex-data e))))
    (is (not (re-find #"s3cr3t" (ex-message e))))))

(deftest ^:parallel template-names-test
  (let [request {:method  "POST"
                 :url     "{{env.base}}/deals/{{params.id}}[[?v={{params.v}}]]"
                 :headers {"Authorization" "Bearer {{secrets.token}}" "X-Key" "{{request.id}}" "X-N" 1}
                 :query   {"app" "{{app.slug}}"}
                 :body    {:type    "json"
                           :content {"by"   {"id" "{{user.id}}" "groups" ["{{user.groups}}"]}
                                     "path" "{{config.path}}"
                                     "n"    2}}}]
    (is (= {:params  #{"id" "v"}
            :user    #{"id" "groups"}
            :env     #{"base"}
            :secrets #{"token"}
            :request #{"id"}
            :app     #{"slug"}
            :action  #{}
            :config  #{"path"}}
           (render/template-names request)))
    (testing "form and text bodies"
      (is (= #{"a" "b"}
             (:params (render/template-names
                       {:method "POST"
                        :url    "https://h/x"
                        :body   {:type "form" :content {"a" "{{params.a}}" "b" "x{{params.b}}"}}}))))
      (is (= #{"t"}
             (:params (render/template-names
                       {:method "POST"
                        :url    "https://h/x"
                        :body   {:type "text" :content "{{params.t}} {{action.entity_id}}"}}))))
      (testing "a graphql body: its variables, never its query"
        (is (= #{"v"}
               (:params (render/template-names
                         {:method "POST"
                          :url    "https://h/graphql"
                          :body   {:type      "graphql"
                                   :query     "{ a(x: \"{{params.q}}\") }"
                                   :variables {"v" ["{{params.v}}"]}}}))))))
    (testing "render-request reports the secrets and env values the template names"
      (is (= {:secret-names #{"token"} :env-names #{"base"}}
             (select-keys (render request {"id" 1}) [:secret-names :env-names]))))))

(deftest ^:parallel path-parameter-names-test
  (doseq [[url names]
          [["{{env.base}}/deals/{{params.id}}/discounts"          #{"id"}]
           ["{{env.base}}/deals/{{params.id}}?v={{params.v}}"     #{"id"}]
           ["{{env.base}}/deals[[/{{params.id}}]]?v={{params.v}}" #{"id"}]
           ["{{env.base}}/deals#{{params.id}}"                    #{}]
           ["https://h/{{user.id}}/{{params.a}}{{params.b}}"      #{"a" "b"}]]]
    (testing url
      (is (= names (render/path-parameter-names {:method "GET" :url url :query {"q" "{{params.q}}"}}))))))

(deftest ^:parallel host-placeholders-ok-test
  (doseq [[url ok?]
          [["https://api.example.com/{{params.id}}"            true]
           ["https://api.example.com"                          true]
           ["{{env.base}}/deals/{{params.id}}"                 true]
           ["{{env.base}}"                                     true]
           ["{{env.scheme}}://{{env.host}}:8443/{{params.id}}" true]
           ["https://user:{{env.pw}}@{{env.host}}/x"           true]
           ["https://[[{{env.sub}}.]]example.com/x"            true]
           ["https://api.example.com?q={{params.q}}"           true]
           ["https://api.example.com#{{params.f}}"             true]
           ["{{env.base}}?q={{params.q}}"                      true]
           ["{{env.base}}[[/{{params.id}}]]"                   true]
           ["{{env.base}}[[?q={{params.q}}]]"                  true]
           ["https://{{params.host}}/x"                        false]
           ["https://api.example.com{{params.path}}"           false]
           ["https://api.example.com:{{params.port}}/x"        false]
           ["https://[[/{{params.a}}]]{{params.host}}/y"       false]
           ["https://h[[/{{params.a}}]][[{{params.x}}]]/y"     false]
           ["{{env.base}}{{params.path}}"                      false]
           ["{{params.base}}/x"                                false]
           ["https://{{secrets.host}}/x"                       false]
           ["http{{params.s}}://api.example.com/x"             false]
           ["https://[[{{params.sub}}.]]example.com/x"         false]
           ["https://{{user.email}}@api.example.com/x"         false]
           ["https://{{config.host}}/x"                        false]]]
    (testing url
      (is (= ok? (render/host-placeholders-ok? {:method "GET" :url url}))))))

(deftest ^:parallel request-template-errors-test
  (testing "a template render-request takes has none"
    (is (nil? (render/request-template-errors {:method  "POST"
                                               :url     "{{env.base}}/deals/{{params.id}}"
                                               :headers {"Authorization" "Bearer {{secrets.token}}"}
                                               :body    {:type "json" :content {"a" ["{{params.a}}"]}}}))))
  (testing "each part render-request refuses whatever the values, by its path"
    (is (= #{[:body] [:headers "X A"] [:headers "X-B"] [:query "q"] [:body :content "a" 0]}
           (set (keys (render/request-template-errors {:method  "GET"
                                                       :url     "https://h/x"
                                                       :headers {"X A" "x" "X-B" "a\nb"}
                                                       :query   {"q" "{{user.password}}"}
                                                       :body    {:type "json" :content {"a" ["{{foo.x}}"]}}}))))))
  (testing "the scheme and host, checked when they are literal"
    (doseq [[url refused?] [["https://{{params.h}}/x" true]
                            ["ftp://h/{{params.a}}"   true]
                            ["/x/{{params.a}}"        true]
                            ["https://h/%{{params.a}}" false]
                            ["{{env.base}}/x"         false]]]
      (testing url
        (is (= refused? (contains? (render/request-template-errors {:method "POST" :url url}) [:url])))
        (when refused?
          (is (= "invalid-parameters"
                 (error-code {:method "POST" :url url} {"h" "h" "a" "a"})))))))
  (testing "a placeholder in the host is refused at save and at render, as Data Studio names the values it may hold"
    (let [message "The scheme and host of the URL must be literal or come from variables."]
      (is (= {[:url] message} (render/request-template-errors {:method "POST" :url "https://{{params.h}}/x"})))
      (is (= message (try
                       (render/render-request {:method "GET" :url "https://{{params.h}}/x"}
                                              (assoc base-ctx :params {"h" "h"}))
                       nil
                       (catch ExceptionInfo e
                         (ex-message e))))))))

(defn- text-body
  "The text body that the template `content` renders to with `params`."
  [content params]
  (body-string (render {:method "POST" :url "https://h/x" :body {:type "text" :content content}} params)))

(defn- text-body-error
  "The save error of a text body whose template is `content`, or nil."
  [content]
  (get (render/request-template-errors {:method "POST" :url "https://h/x" :body {:type "text" :content content}})
       [:body :content]))

(deftest ^:parallel literal-braces-test
  (testing "in a run of backslashes right before a pair, each \\\\ is one backslash and an odd last \\ makes the pair text"
    (doseq [[template expected] [["\\{{name}} \\[[1,2]] {{params.n}}" "{{name}} [[1,2]] 5"]
                                 ["\\{{"                              "{{"]
                                 ["\\\\{{params.n}}"                  "\\5"]
                                 ["\\\\\\{{"                          "\\{{"]
                                 ["C:\\files\\{{params.n}}"           "C:\\files{{params.n}}"]
                                 ["\\}} \\]] \\[[ \\\\]]"             "}} ]] [[ \\]]"]
                                 ["[[a \\]] {{params.n}}]]"           "a ]] 5"]
                                 ["[[{{params.n}}\\\\]]"              "5\\"]]]
      (testing template
        (is (nil? (text-body-error template)))
        (is (= expected (text-body template {"n" 5}))))))
  (testing "backslashes before anything else stay as written"
    (doseq [template ["a\\b" "a\\\\b" "a\\{b" "\\" "{{params.n}}\\"]]
      (testing template
        (is (= (str/replace template "{{params.n}}" "5") (text-body template {"n" 5}))))))
  (testing "the escape reads the first pair after the backslashes, so it wins over the rule that only the last two of
            three or more { open a placeholder"
    (is (= "{{{x}}" (text-body "\\{{{x}}" {})))
    (testing "with an even run, the backslashes are text and that rule applies"
      (is (= "\\{5" (text-body "\\\\{{{params.n}}" {"n" 5})))))
  (testing "in every template string, and an escaped placeholder names nothing"
    (let [request  {:method  "POST"
                    :url     "https://h/x?q=a\\[[b"
                    :headers {"X-T" "\\{{params.x}}"}
                    :body    {:type "json" :content {"t" "\\{{params.x}}"}}}
          rendered (render request {})]
      (is (= "https://h/x?q=a[[b" (:url rendered)))
      (is (= {"X-T" "{{params.x}}"} (:headers rendered)))
      (is (= {"t" "{{params.x}}"} (json/decode (body-string rendered))))
      (is (= #{} (:params (render/template-names request)))))))

(deftest ^:parallel no-quote-rule-test
  (testing "an apostrophe doesn't change how the text after it reads"
    (doseq [template ["Don't {{x" "Do {{x" "It's [[String]]" "'{{x'"]]
      (testing template
        (is (some? (text-body-error template)))))
    (is (= "It's 5" (text-body "It's {{params.n}}" {"n" 5})))
    (is (= "'5' [[it's]] '" (text-body "'{{params.n}}' \\[[it's]] '" {"n" 5})))))

(deftest ^:parallel lone-pairs-test
  (testing "[[...]] without a placeholder, and a lone {{ or [[, are refused"
    (doseq [template ["[[String]]" "{{" "a {{b" "[[a {{params.n}}"]]
      (testing template
        (is (some? (text-body-error template))))))
  (testing "a lone }} or ]] is text, compact GraphQL's }}} included"
    (doseq [template ["a }} b" "a ]] b" "{a{b}}}"]]
      (testing template
        (is (nil? (text-body-error template)))
        (is (= template (text-body template {})))))))

(deftest ^:parallel code-points-refused-test
  (testing "a template holding a character an escape stands for is refused, naming the character"
    (doseq [[c code] [["\uE000" "U+E000"] ["\uE001" "U+E001"] ["\uE002" "U+E002"] ["\uE003" "U+E003"] ["\uE004" "U+E004"]]]
      (testing code
        (is (str/includes? (str (text-body-error (str "a" c "b"))) code))
        (is (= "invalid-parameters" (error-code {:method "GET" :url (str "https://h/x?q=" c)} {})))))))

(deftest ^:parallel native-query-parse-unchanged-test
  (testing "a native query parses as before: a pair after an apostrophe is text, and a backslash escapes nothing"
    (is (= ["SELECT 'Don''t {{x', '\\"
            {:lib/type :metabase.lib.parameters.parse.types/param :k "y"}
            "' FROM t WHERE a = "
            {:lib/type :metabase.lib.parameters.parse.types/param :k "a"}
            " "
            {:lib/type :metabase.lib.parameters.parse.types/optional
             :args     ["AND b = " {:lib/type :metabase.lib.parameters.parse.types/param :k "b"}]}]
           (lib/parse-parameters "SELECT 'Don''t {{x', '\\{{y}}' FROM t WHERE a = {{a}} [[AND b = {{b}}]]")))))

(defn- filled-text
  "The text body template `content` with the config values `config` filled in, as template text."
  [content config]
  (get-in (render/fill-config {:method "POST" :url "https://h/x" :body {:type "text" :content content}} config {})
          [:body :content]))

(deftest ^:parallel fill-config-block-of-config-values-test
  (testing "a block whose only placeholders are config ones is written as its text once they are set, since a block
            needs a placeholder"
    (is (= "https://h/x?l=a%20b"
           (:url (render/fill-config {:method "GET" :url "https://h/x[[?l={{config.l}}]]"} {"l" "a b"} {}))))
    (is (= "a=X[[&b={{params.b}}]]" (filled-text "[[a={{config.x}}[[&b={{params.b}}]]]]" {"x" "X"})))
    (testing "a block that keeps another placeholder stays a block"
      (is (= "[[X{{params.p}}]]" (filled-text "[[{{config.x}}{{params.p}}]]" {"x" "X"})))))
  (testing "it is left out when one of them isn't set, as rendering leaves out a block"
    (is (= "https://h/x" (:url (render/fill-config {:method "GET" :url "https://h/x[[?l={{config.l}}]]"} {} {}))))))

(deftest ^:parallel fill-config-bracket-runs-test
  (testing "a config value ending in a run of the bracket of the delimiter after it keeps every bracket on its side"
    (doseq [[content c] [["[[{{params.p}} {{config.c}}]]" "a]]]"]
                         ["[[{{params.p}} {{config.c}}]]" "a]]]]]"]
                         ["[[{{params.p}} {{config.c}}]]" "a]]"]
                         ["[[{{params.p}} {{config.c}}]]" "x\\\\]]]"]
                         ["{{config.c}}[[{{params.p}}]]"  "x\\[[["]
                         ["{{config.c}}[[{{params.p}}]]"  "x\\[[\\[[["]]]
      (testing [content c]
        (let [filled (filled-text content {"c" c})
              text   (first (#'render/tokens c))]
          (is (= (str/replace content #"\{\{params\.p\}\}|\{\{config\.c\}\}|\[\[|\]\]" {"{{params.p}}" "1"
                                                                                        "{{config.c}}" text
                                                                                        "[[" ""
                                                                                        "]]" ""})
                 (text-body filled {"p" 1})))
          (testing "and the block is left out whole"
            (is (= (if (str/starts-with? content "[[") "" text)
                   (text-body filled {})))))))))

(deftest ^:parallel fill-config-name-ending-in-brace-test
  (testing "a placeholder name ending in } keeps it"
    (let [filled (filled-text "{{env.a} }} {{secrets.b} }}" {})]
      (is (= "{{env.a} }} {{secrets.b} }}" filled))
      (is (= {:env #{"a}"} :secrets #{"b}"}}
             (select-keys (render/template-names {:method "POST" :url "https://h/x" :body {:type "text" :content filled}})
                          [:env :secrets]))))))
