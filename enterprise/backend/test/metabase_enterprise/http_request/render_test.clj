(ns metabase-enterprise.http-request.render-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.test-util :refer [thrown]]
   [metabase-enterprise.http-request.render :as render]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [ring.util.codec :as codec])
  (:import
   (java.net URI)
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(def ^:private base-ctx
  {:params    {}
   :user      {"id" 7 "email" "ada@example.com" "groups" ["Admins" "Sales"]}
   :variables {"base" "http://h:4600"}
   :secrets   {"token" "t+k/n"}
   :request   {"id" "req-1"}
   :app       {"slug" "crm" "entity_id" "app-eid"}
   :action    {"entity_id" "action-eid"}})

(defn- render
  "Renders `request` with `params`, in [[base-ctx]] with the parts `ctx` holds in place of its own."
  ([request params]
   (render request params {}))
  ([request params ctx]
   (render/render-request request (merge base-ctx ctx {:params params}))))

(defn- body-string [rendered]
  (some-> ^bytes (:body-bytes rendered) (String. StandardCharsets/UTF_8)))

(def ^:private url-cases
  "`[url query params variables expected raw-query]`: the URL a GET renders to, `variables` in place of the context's
  when it isn't nil, and the raw query `java.net.URI` reads from it when `raw-query` isn't nil."
  [;; params, user and request values are url-encoded, `+` too; variables and secrets go raw before the URL's
   ;; first `?`, so a base URL or a secret path works, and url-encoded after it, as a query value needs
   ["{{variables.base}}/deals/{{params.id}}"             nil {"id" "a/b c"} nil "http://h:4600/deals/a%2Fb%20c"]
   ["{{variables.base}}/u/{{user.email}}/{{request.id}}" nil {}             nil
    "http://h:4600/u/ada%40example.com/req-1"]
   ["{{variables.base}}/p?n={{params.n}}"                nil {"n" "1+1"}    nil "http://h:4600/p?n=1%2B1"]
   ["{{variables.base}}/s?key={{secrets.token}}"         nil {}             nil "http://h:4600/s?key=t%2Bk%2Fn"]
   ["{{variables.base}}/hooks/{{secrets.token}}"         nil {}             nil "http://h:4600/hooks/t+k/n"]
   ["https://h/x[[?key={{secrets.token}}]]"              nil {}             nil "https://h/x?key=t%2Bk%2Fn"]
   ["{{variables.base}}/{{secrets.token}}"               nil {}             {"base" "http://h:4600/s?v=1"}
    "http://h:4600/s?v=1/t%2Bk%2Fn"]
   ;; query entries go after a literal query with &, else after ?, and nothing for none
   ["https://h/search?v=2" {"q" "{{params.q}}"} {"q" "a b"} nil "https://h/search?v=2&q=a+b"]
   ["https://h/search"     {"q" "{{params.q}}"} {"q" "a b"} nil "https://h/search?q=a+b"]
   ["https://h/search?v=2" {}                   {"q" "a b"} nil "https://h/search?v=2"]
   ["https://h/search"     {}                   {"q" "a b"} nil "https://h/search"]
   ["https://h/search"     nil                  {"q" "a b"} nil "https://h/search"]
   ["https://h/x"          {"b" "{{params.b}}"} {}          nil "https://h/x"]
   ;; and before a fragment, which the client doesn't send, so the upstream gets them
   ["https://h.example/x#frag"     {"a" "{{params.v}}"} {"v" "1"} nil "https://h.example/x?a=1#frag"     "a=1"]
   ["https://h.example/x?v=2#frag" {"a" "{{params.v}}"} {"v" "1"} nil "https://h.example/x?v=2&a=1#frag" "v=2&a=1"]
   ["https://h.example/x#frag?b=2" {"a" "{{params.v}}"} {"v" "1"} nil "https://h.example/x?a=1#frag?b=2" "a=1"]
   ;; an optional block is left out when a value in it is missing
   ["https://h/x?count={{params.c}}[[&note={{params.n}}]]" nil {"c" 3} nil "https://h/x?count=3"]
   ;; a host with an underscore, as a Docker service name has, renders though `URI` reads no host from it
   ["http://crm_backend:4600/deals/{{params.id}}" nil {"id" 7} nil
    "http://crm_backend:4600/deals/7"]
   ["{{variables.base}}/deals"                    nil {}       {"base" "http://crm_backend:4600"}
    "http://crm_backend:4600/deals"]
   ;; values after the host render
   ["https://api.example.com?q={{params.q}}" nil {"q" "a"}  nil "https://api.example.com?q=a"]
   ["{{variables.base}}?q={{params.q}}"      nil {"q" "a"}  nil "http://h:4600?q=a"]
   ["{{variables.base}}[[/{{params.id}}]]"   nil {"id" "7"} nil "http://h:4600/7"]
   ["{{variables.base}}[[/{{params.id}}]]"   nil {}         nil "http://h:4600"]
   ;; dots inside a segment are kept
   ["{{variables.base}}/deals/{{params.id}}/notes" nil {"id" "a..b"} nil "http://h:4600/deals/a..b/notes"]
   ["{{variables.base}}/deals/{{params.id}}/notes" nil {"id" "..."}  nil "http://h:4600/deals/.../notes"]
   ["{{variables.base}}/deals/{{params.id}}/notes" nil {"id" ".x"}   nil "http://h:4600/deals/.x/notes"]])

(deftest ^:parallel url-test
  (doseq [[url query params variables expected raw-query] url-cases]
    (testing [url query params]
      (let [rendered (:url (render (cond-> {:method "GET" :url url} query (assoc :query query))
                                   params
                                   (if variables {:variables variables} {})))]
        (is (= expected rendered))
        (when raw-query
          (is (= raw-query (.getRawQuery (URI. ^String rendered))))))))
  (testing "query entries keep the order of the query map, past the 8 keys of an array map too"
    (let [query (into {} (for [i (range 10)] [(str "k" i) (str "{{params.k" i "}}")]))]
      (is (= (str "https://h/x?" (str/join "&" (for [[k] query] (str k "=" (subs k 1)))))
             (:url (render {:method "GET" :url "https://h/x" :query query}
                           (into {} (for [i (range 10)] [(str "k" i) (str i)])))))))))

(def ^:private render-refusals
  "`[request params ctx expected]`: what rendering `request` with `params`, in [[base-ctx]] with `ctx` in place of its
  parts, throws, `expected` being the keys of its ex-data, with its `:message`, to compare."
  (concat
   ;; a missing parameter outside an optional block
   [[{:method "GET" :url "https://h/deals/{{params.id}}"} {} {}
     {:status-code 400 :error-code "invalid-parameters" :errors {"id" "This value is required."}
      :message "Missing values for {{params.id}}."}]]
   ;; a variable or secret that isn't set, even in an optional block
   (for [url ["https://h/x?k={{secrets.other}}" "{{variables.other}}/x" "https://h/x[[?k={{secrets.other}}]]"]]
     [{:method "GET" :url url} {} {} {:status-code 400 :error-code "not-configured"}])
   ;; an unknown placeholder, the old name of `variables.*` included
   (for [url ["https://h/{{deal_id}}" "https://h/{{foo.x}}" "https://h/{{user.password}}" "https://h/{{params.}}"
              "https://h/{{env.base}}"]]
     [{:method "GET" :url url} {"deal_id" 1} {} {:status-code 400 :error-code "invalid-parameters"}])
   ;; a header value with a CR or LF, whole or mixed
   (for [template ["{{params.v}}" "note: {{params.v}}"]
         v        ["a\r\nX-Evil: 1" "a\nb" "a\rb"]]
     [{:method "GET" :url "https://h/x" :headers {"X-Note" template}} {"v" v} {}
      {:status-code 400 :error-code "invalid-parameters"}])
   ;; a header name that isn't an RFC 9110 token, whether or not its value is set
   (for [header-name ["X-A\r\nHost" "Host " "" "X A" "X:A"]
         template    ["{{params.v}}" "fixed"]]
     [{:method "GET" :url "https://h/x" :headers {header-name template}} {} {}
      {:status-code 400 :error-code "invalid-parameters"}])
   ;; a `.` or `..` path segment, also between backslashes
   (for [id [".." "." "../admin" "..\\admin"]]
     [{:method "GET" :url "{{variables.base}}/deals/{{params.id}}/notes"} {"id" id} {}
      {:error-code "invalid-parameters"}])
   ;; a GET with a body
   [[{:method "GET" :url "https://h/x" :body {:type "json" :content {}}} {} {} {:error-code "invalid-parameters"}]]
   ;; the rendered URL is checked: scheme from a variable, syntax, empty host, a parameter in the host
   (for [[url variables] [["{{variables.base}}/x"      {"base" "file:///etc/passwd"}]
                          ["ftp://h/x"                 {}]
                          ["{{variables.base}}/x"      {"base" "http://h 1"}]
                          ["https:///x"                {}]]]
     [{:method "GET" :url url} {"host" "h"} {:variables variables} {:error-code "invalid-parameters"}])
   ;; an authority that is not a host and port
   (for [url ["http://a@b@c/x" "http://crm_backend:4600:1/x" "http://crm_backend:46a/x" "http://crm%5Fbackend/x"]]
     [{:method "GET" :url url} {} {} {:error-code "invalid-parameters"}])
   ;; a variable holding part of the scheme can't hand the host to a parameter, though the template passes save
   (for [[url variables] [["{{variables.scheme}}//{{params.host}}/x" {"scheme" "https:"}]
                          ["{{variables.a}}/{{params.b}}/x"          {"a" "https:/"}]]]
     [{:method "GET" :url url} {"host" "evil" "b" "evil"} {:variables variables}
      {:status-code 400 :error-code "invalid-parameters"}])
   ;; what `request-template-errors` finds: the same host message, and a character an escape stands for
   [[{:method "GET" :url "https://{{params.h}}/x"} {"h" "h"} {}
     {:error-code "invalid-parameters" :message "The scheme and host of the URL must be literal or come from variables."}]
    [{:method "GET" :url "https://h/x?q=\uE000"} {} {} {:error-code "invalid-parameters"}]]))

(deftest ^:parallel render-refusals-test
  (doseq [[request params ctx expected] render-refusals]
    (testing [request params ctx]
      (is (= expected (select-keys (thrown #(render request params ctx)) (keys expected)))))))

(deftest ^:parallel invalid-url-message-leaves-out-secrets-test
  (let [{:keys [error-code message]} (thrown #(render {:method "GET" :url "https://h/x/{{secrets.token}}"} {}
                                                      {:secrets {"token" "s3cr3t value"}}))]
    (is (= "invalid-parameters" error-code))
    (is (not (re-find #"s3cr3t" message)))))

(deftest ^:parallel missing-non-parameter-value-renders-empty-test
  (testing "a missing value that isn't a parameter's, as a user's last name or the app in a test, is empty text, and a
            whole value is left out, as a missing parameter is"
    (let [rendered (render {:method  "POST"
                            :url     "https://h/x?app={{app.slug}}"
                            :headers {:x-user "{{user.id}} {{user.last_name}}" :x-last "{{user.last_name}}"}
                            :body    {:type    "json"
                                      :content {:who "{{user.first_name}} {{user.last_name}}" :last "{{user.last_name}}"}}}
                           {}
                           {:app {}})]
      (is (= "https://h/x?app=" (:url rendered)))
      (is (= {"x-user" "7 "} (:headers rendered)))
      (is (= {"who" " "} (json/decode (body-string rendered)))))))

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
      (is (= {"a" "1"} (:headers (rendered "json")))))))

(deftest ^:parallel optional-block-test
  (let [request {:method "POST"
                 :url    "https://h/x"
                 :body   {:type "text" :content "count={{params.c}}[[ note={{params.n}}]]"}}]
    (is (= "count=3" (body-string (render request {"c" 3}))))
    (is (= "count=3 note=hi" (body-string (render request {"c" 3 "n" "hi"}))))))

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

(deftest ^:parallel header-token-names-kept-test
  (is (= {"X-Api-Key" "k"}
         (:headers (render {:method "GET" :url "https://h/x" :headers {"X-Api-Key" "{{params.v}}"}} {"v" "k"})))))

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
  (testing "none: no body and no Content-Type, for a GET with type none too"
    (is (= {:method :post :body-bytes nil :content-type nil}
           (select-keys (render {:method "POST" :url "https://h/x"} {}) [:method :body-bytes :content-type])))
    (is (nil? (:body-bytes (render {:method "GET" :url "https://h/x" :body {:type "none"}} {})))))
  (testing "DELETE may have a body"
    (is (= "{}" (body-string (render {:method "DELETE" :url "https://h/x" :body {:type "json" :content {}}} {})))))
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

(defn- commented
  "A GraphQL query that parses, with `text` in a comment, which the parser skips and the placeholder check doesn't."
  [text]
  (str "# " text "\n{ a }"))

(deftest ^:parallel graphql-query-test
  (let [refusal (fn [query]
                  (get (render/request-template-errors {:method "POST"
                                                        :url    "https://h/graphql"
                                                        :body   {:type "graphql" :query query}})
                       [:body :query]))]
    (testing "a query that names a placeholder of a known namespace is refused, pointing to variables, before it is
              parsed; one that isn't valid GraphQL is refused with the parser's message"
      (doseq [[query expected]
              (concat
               (for [text ["{{params.x}}" "{{ params.x }}" "{{user.email}}" "{{variables.base}}" "{{secrets.token}}"
                           "{{request.id}}" "{{app.slug}}" "{{action.entity_id}}" "{{{params.x}}}"
                           "\\{{params.x}}" "[[{{params.x}}]]"]]
                 [(commented text) :placeholder])
               (for [text ["{{params.x" "{{x}}" "{{params}}" "{{Params.x}}" "{{paramsx.y}}" "{{foo.x}}" "{{config.team}}"
                           "{{\"a\": 1}}"
                           "{params.x}" "$params.x"]]
                 [(commented text) nil])
               [["{ a(b: \"{{params.x}}\") }"                          :placeholder]
                ["{{params.x}}"                                        :placeholder]
                ["query Q($l: [[String!]!]) { a(labels: $l) {b {c}}}" nil]
                [graphql-query                                         nil]
                ["mutation"                                            :syntax]
                ["# only a comment"                                    :syntax]
                ["{ a(labels: [[String!]!]) }}}"                       :syntax]])]
        (testing (pr-str query)
          (is (= expected (condp re-find (str (refusal query))
                            #"Pass values as \$name through variables\." :placeholder
                            #"^The query isn't valid GraphQL: "         :syntax
                            nil))))))))

(deftest graphql-syntax-message-locale-test
  (testing "the parser's message is English whatever the JVM's default locale, which the site locale sets"
    (mt/with-locale! "de"
      (is (= "The query isn't valid GraphQL: Invalid syntax with offending token '<EOF>' at line 1 column 9"
             (get (render/request-template-errors {:method "POST"
                                                   :url    "https://h/graphql"
                                                   :body   {:type "graphql" :query "mutation"}})
                  [:body :query]))))))

(def ^:private graphql-writes-cases
  "Whether each GraphQL query writes: a mutation or a subscription, wherever it comes, as graphql-java reads it."
  [["mutation M { a }"                                             true]
   ["subscription { s }"                                           true]
   ["query Q { a } mutation W { b }"                               true]
   [graphql-query                                                  false]
   ;; a query that doesn't parse, which a save refuses, is no write
   ["mutation"                                                     false]])

(deftest ^:parallel write-reason-test
  (testing "a GraphQL mutation or subscription writes"
    (doseq [[query writes?] graphql-writes-cases]
      (testing (pr-str query)
        (is (= (when writes? "A GraphQL mutation or subscription writes, so it can't cache its result.")
               (render/write-reason {:method "POST" :url "https://h/x" :body {:type "graphql" :query query}} {}))))))
  (testing "an idempotency key, then a method that writes"
    (doseq [[request names expected]
            [[{:method "GET"}                  {}                  nil]
             [{:method "POST"}                 {:request #{}}      nil]
             [{:method "POST"}                 {:request #{"id"}}  "A request that sends {{request.id}}, an idempotency key, can't cache its result."]
             [{:method "PUT"}                  {:request #{"id"}}  "A request that sends {{request.id}}, an idempotency key, can't cache its result."]
             [{:method "PUT"}                  nil                 "A PUT request writes, so it can't cache its result."]
             [{:method "PATCH"}                {}                  "A PATCH request writes, so it can't cache its result."]
             [{:method "DELETE"}               {}                  "A DELETE request writes, so it can't cache its result."]]]
      (testing [request names]
        (is (= expected (render/write-reason (assoc request :url "https://h/x") names)))))))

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

(deftest ^:parallel template-names-test
  (let [request {:method  "POST"
                 :url     "{{variables.base}}/deals/{{params.id}}[[?v={{params.v}}]]"
                 :headers {"Authorization" "Bearer {{secrets.token}}" "X-Key" "{{request.id}}"}
                 :query   {"app" "{{app.slug}}"}
                 :body    {:type    "json"
                           :content {"by" {"id" "{{user.id}}" "groups" ["{{user.groups}}"]}
                                     "n"  2}}}]
    (is (= {:params    #{"id" "v"}
            :user      #{"id" "groups"}
            :variables #{"base"}
            :secrets   #{"token"}
            :request   #{"id"}
            :app       #{"slug"}
            :action    #{}}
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
    (testing "nil for a template that doesn't parse or names an unknown placeholder"
      (is (nil? (render/template-names {:method "GET" :url "https://h/{{params.a"})))
      (is (nil? (render/template-names {:method "GET" :url "https://h/x" :headers {"X-A" "{{x}}"}}))))
    (testing "render-request reports the secrets the template names"
      (is (= #{"token"} (:secret-names (render request {"id" 1})))))))

(deftest ^:parallel path-parameter-names-test
  (doseq [[url names]
          [["{{variables.base}}/deals/{{params.id}}/discounts"          #{"id"}]
           ["{{variables.base}}/deals/{{params.id}}?v={{params.v}}"     #{"id"}]
           ["{{variables.base}}/deals[[/{{params.id}}]]?v={{params.v}}" #{"id"}]
           ;; a block is taken as present, so a literal `?` in one ends the path
           ["{{variables.base}}/deals[[?v={{params.v}}]]/{{params.id}}" #{}]
           ["{{variables.base}}/deals#{{params.id}}"                    #{}]
           ["https://h/{{user.id}}/{{params.a}}{{params.b}}"            #{"a" "b"}]]]
    (testing url
      (is (= names (render/path-parameter-names {:method "GET" :url url :query {"q" "{{params.q}}"}}))))))

(deftest ^:parallel request-template-errors-test
  (testing "a template render-request takes has none"
    (is (nil? (render/request-template-errors {:method  "POST"
                                               :url     "{{variables.base}}/deals/{{params.id}}"
                                               :headers {"Authorization" "Bearer {{secrets.token}}"}
                                               :body    {:type "json" :content {"a" ["{{params.a}}"]}}}))))
  (testing "each part render-request refuses whatever the values, by its path"
    (is (= #{[:body] [:headers "X A"] [:headers "X-B"] [:query "q"] [:body :content "a" 0]}
           (set (keys (render/request-template-errors {:method  "GET"
                                                       :url     "https://h/x"
                                                       :headers {"X A" "x" "X-B" "a\nb"}
                                                       :query   {"q" "{{user.password}}"}
                                                       :body    {:type "json" :content {"a" ["{{foo.x}}"]}}}))))))
  (testing "a GET can't have a graphql body, as it can't have any"
    (is (= {[:body] "A GET request can't have a body."}
           (render/request-template-errors {:method "GET" :url "https://h/x" :body {:type "graphql" :query "{ a }"}}))))
  (testing "header names equal ignoring case are refused, keyed by each, as their order would matter"
    (let [message "Header names can't differ only in case: X-A, x-a."]
      (is (= {[:headers :X-A] message [:headers :x-a] message}
             (render/request-template-errors {:method "GET" :url "https://h/x" :headers {:X-A "1" :x-a "2"}}))))
    (is (nil? (render/request-template-errors {:method "GET" :url "https://h/x" :headers {:X-A "1" :X-B "2"}}))))
  (testing "the scheme and host hold only literal text and {{variables.*}} placeholders, with every block in but one
            that starts with /, ? or #, and a literal scheme and host are those of an http or https URL"
    (doseq [[url refused?] [["https://api.example.com/{{params.id}}"                        false]
                            ["https://api.example.com"                                      false]
                            ["{{variables.base}}/deals/{{params.id}}"                       false]
                            ["{{variables.base}}"                                           false]
                            ["{{variables.scheme}}://{{variables.host}}:8443/{{params.id}}" false]
                            ["https://user:{{variables.pw}}@{{variables.host}}/x"           false]
                            ["https://[[{{variables.sub}}.]]example.com/x"                  false]
                            ["https://api.example.com?q={{params.q}}"                       false]
                            ["https://api.example.com#{{params.f}}"                         false]
                            ["{{variables.base}}?q={{params.q}}"                            false]
                            ["{{variables.base}}[[/{{params.id}}]]"                         false]
                            ["{{variables.base}}[[?q={{params.q}}]]"                        false]
                            ["https://h/%{{params.a}}"                                      false]
                            ["{{variables.base}}/x"                                         false]
                            ["https://{{params.host}}/x"                                    true]
                            ["https://api.example.com{{params.path}}"                       true]
                            ["https://api.example.com:{{params.port}}/x"                    true]
                            ["https://[[/{{params.a}}]]{{params.host}}/y"                   true]
                            ["https://h[[/{{params.a}}]][[{{params.x}}]]/y"                 true]
                            ["{{variables.base}}{{params.path}}"                            true]
                            ["{{params.base}}/x"                                            true]
                            ["https://{{secrets.host}}/x"                                   true]
                            ["http{{params.s}}://api.example.com/x"                         true]
                            ["https://[[{{params.sub}}.]]example.com/x"                     true]
                            ["https://{{user.email}}@api.example.com/x"                     true]
                            ["ftp://h/{{params.a}}"                                         true]
                            ["/x/{{params.a}}"                                              true]
                            ["{{variables.scheme}}//{{params.host}}/x"                      false]
                            ["{{variables.a}}/{{params.b}}/x"                               false]]]
      (testing url
        (is (= refused? (contains? (render/request-template-errors {:method "POST" :url url}) [:url])))))))

(defn- text-body
  "The text body that the template `content` renders to with `params`."
  [content params]
  (body-string (render {:method "POST" :url "https://h/x" :body {:type "text" :content content}} params)))

(defn- text-body-error
  "The save error of a text body whose template is `content`, or nil."
  [content]
  (get (render/request-template-errors {:method "POST" :url "https://h/x" :body {:type "text" :content content}})
       [:body :content]))

(def ^:private text-template-cases
  "`[template expected]`: the text a text body template renders to with `{{params.n}}` 5, or `::refused` when a save
  refuses it."
  [;; in a run of backslashes right before a pair, each \\ is one backslash and an odd last \ makes the pair text
   ["\\{{name}} \\[[1,2]] {{params.n}}" "{{name}} [[1,2]] 5"]
   ["\\{{"                              "{{"]
   ["\\\\{{params.n}}"                  "\\5"]
   ["\\\\\\{{"                          "\\{{"]
   ["C:\\files\\{{params.n}}"           "C:\\files{{params.n}}"]
   ["\\}} \\]] \\[[ \\\\]]"             "}} ]] [[ \\]]"]
   ["[[a \\]] {{params.n}}]]"           "a ]] 5"]
   ["[[{{params.n}}\\\\]]"              "5\\"]
   ;; backslashes before anything else stay as written
   ["a\\b"                              "a\\b"]
   ["a\\\\b"                            "a\\\\b"]
   ["a\\{b"                             "a\\{b"]
   ["\\"                                "\\"]
   ["{{params.n}}\\"                    "5\\"]
   ;; the escape reads the first pair after the backslashes, so it wins over the rule that only the last two of three
   ;; or more { open a placeholder; with an even run the backslashes are text and that rule applies
   ["\\{{{x}}"                          "{{{x}}"]
   ["\\\\{{{params.n}}"                 "\\{5"]
   ;; an apostrophe doesn't change how the text after it reads
   ["Don't {{x"                         ::refused]
   ["Do {{x"                            ::refused]
   ["It's [[String]]"                   ::refused]
   ["'{{x'"                             ::refused]
   ["It's {{params.n}}"                 "It's 5"]
   ["'{{params.n}}' \\[[it's]] '"       "'5' [[it's]] '"]
   ;; [[...]] without a placeholder, and a lone {{ or [[, are refused; a lone }} or ]] is text, compact GraphQL's }}}
   ;; included
   ["[[String]]"                        ::refused]
   ["{{"                                ::refused]
   ["a {{b"                             ::refused]
   ["[[a {{params.n}}"                  ::refused]
   ["a }} b"                            "a }} b"]
   ["a ]] b"                            "a ]] b"]
   ["{a{b}}}"                           "{a{b}}}"]])

(deftest ^:parallel text-template-test
  (doseq [[template expected] text-template-cases]
    (testing template
      (if (= ::refused expected)
        (is (some? (text-body-error template)))
        (do (is (nil? (text-body-error template)))
            (is (= expected (text-body template {"n" 5}))))))))

(deftest ^:parallel literal-braces-in-every-string-test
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

(deftest ^:parallel code-points-refused-test
  (testing "a template holding a character an escape stands for is refused, naming the character"
    (doseq [[c code] [["\uE000" "U+E000"] ["\uE001" "U+E001"] ["\uE002" "U+E002"] ["\uE003" "U+E003"] ["\uE004" "U+E004"]]]
      (testing code
        (is (str/includes? (str (text-body-error (str "a" c "b"))) code))))))
