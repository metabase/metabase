(ns metabase-enterprise.http-request.render-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [metabase-enterprise.http-actions.test-util :refer [thrown]]
   [metabase-enterprise.http-request.render :as render]
   [metabase.lib.core :as lib]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [ring.util.codec :as codec])
  (:import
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

(def ^:private url-cases
  "`[url query params env expected raw-query]`: the URL a GET renders to, `env` in place of the context's when it isn't
  nil, and the raw query `java.net.URI` reads from it when `raw-query` isn't nil."
  [;; params, user, request and config values are url-encoded, `+` too; env values and secrets go raw before the URL's
   ;; first `?`, so a base URL or a secret path works, and url-encoded after it, as a query value needs
   ["{{env.base}}/deals/{{params.id}}"             nil {"id" "a/b c"} nil "http://h:4600/deals/a%2Fb%20c"]
   ["{{env.base}}/u/{{user.email}}/{{request.id}}" nil {}             nil "http://h:4600/u/ada%40example.com/req-1"]
   ["{{env.base}}/c/{{config.path}}"               nil {}             nil "http://h:4600/c/x%2Fy"]
   ["{{env.base}}/p?n={{params.n}}"                nil {"n" "1+1"}    nil "http://h:4600/p?n=1%2B1"]
   ["{{env.base}}/s?key={{secrets.token}}"         nil {}             nil "http://h:4600/s?key=t%2Bk%2Fn"]
   ["{{env.base}}/hooks/{{secrets.token}}"         nil {}             nil "http://h:4600/hooks/t+k/n"]
   ["https://h/x[[?key={{secrets.token}}]]"        nil {}             nil "https://h/x?key=t%2Bk%2Fn"]
   ["{{env.base}}/{{secrets.token}}"               nil {}             {"base" "http://h:4600/s?v=1"}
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
   ["http://crm_backend:4600/deals/{{params.id}}" nil {"id" 7} nil                                "http://crm_backend:4600/deals/7"]
   ["{{env.base}}/deals"                          nil {}       {"base" "http://crm_backend:4600"} "http://crm_backend:4600/deals"]
   ;; values after the host render
   ["https://api.example.com?q={{params.q}}" nil {"q" "a"}  nil "https://api.example.com?q=a"]
   ["{{env.base}}?q={{params.q}}"            nil {"q" "a"}  nil "http://h:4600?q=a"]
   ["{{env.base}}[[/{{params.id}}]]"         nil {"id" "7"} nil "http://h:4600/7"]
   ["{{env.base}}[[/{{params.id}}]]"         nil {}         nil "http://h:4600"]
   ;; dots inside a segment are kept
   ["{{env.base}}/deals/{{params.id}}/notes" nil {"id" "a..b"} nil "http://h:4600/deals/a..b/notes"]
   ["{{env.base}}/deals/{{params.id}}/notes" nil {"id" "..."}  nil "http://h:4600/deals/.../notes"]
   ["{{env.base}}/deals/{{params.id}}/notes" nil {"id" ".x"}   nil "http://h:4600/deals/.x/notes"]])

(deftest ^:parallel url-test
  (doseq [[url query params env expected raw-query] url-cases]
    (testing [url query params]
      (let [rendered (:url (render (cond-> {:method "GET" :url url} query (assoc :query query))
                                   params
                                   (if env {:env env} {})))]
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
   ;; an env value or secret that isn't set, even in an optional block
   (for [url ["https://h/x?k={{secrets.other}}" "{{env.other}}/x" "https://h/x[[?k={{secrets.other}}]]"]]
     [{:method "GET" :url url} {} {} {:status-code 400 :error-code "not-configured"}])
   ;; an unknown placeholder
   (for [url ["https://h/{{deal_id}}" "https://h/{{foo.x}}" "https://h/{{user.password}}" "https://h/{{params.}}"]]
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
     [{:method "GET" :url "{{env.base}}/deals/{{params.id}}/notes"} {"id" id} {} {:error-code "invalid-parameters"}])
   ;; a GET with a body
   [[{:method "GET" :url "https://h/x" :body {:type "json" :content {}}} {} {} {:error-code "invalid-parameters"}]]
   ;; the rendered URL is checked: scheme from env, syntax, empty host, a parameter in the host
   (for [[url env] [["{{env.base}}/x"            {"base" "file:///etc/passwd"}]
                    ["ftp://h/x"                 {}]
                    ["{{env.base}}/x"            {"base" "http://h 1"}]
                    ["https:///x"                {}]]]
     [{:method "GET" :url url} {"host" "h"} {:env env} {:error-code "invalid-parameters"}])
   ;; an authority that is not a host and port
   (for [url ["http://a@b@c/x" "http://crm_backend:4600:1/x" "http://crm_backend:46a/x" "http://crm%5Fbackend/x"]]
     [{:method "GET" :url url} {} {} {:error-code "invalid-parameters"}])
   ;; an env value holding part of the scheme can't hand the host to a parameter, though the template passes save
   (for [[url env] [["{{env.scheme}}//{{params.host}}/x" {"scheme" "https:"}]
                    ["{{env.a}}/{{params.b}}/x"          {"a" "https:/"}]]]
     [{:method "GET" :url url} {"host" "evil" "b" "evil"} {:env env} {:status-code 400 :error-code "invalid-parameters"}])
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
               (for [text ["{{params.x}}" "{{ params.x }}" "{{user.email}}" "{{env.base}}" "{{secrets.token}}"
                           "{{request.id}}" "{{app.slug}}" "{{action.entity_id}}" "{{config.team}}" "{{{params.x}}}"
                           "\\{{params.x}}" "[[{{params.x}}]]"]]
                 [(commented text) :placeholder])
               (for [text ["{{params.x" "{{x}}" "{{params}}" "{{Params.x}}" "{{paramsx.y}}" "{{foo.x}}" "{{\"a\": 1}}"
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
   ["fragment F on Issue { id } mutation { issueCreate { ...F } }" true]
   [graphql-query                                                  false]
   ["{ mutationLog { id } }"                                       false]
   ["query Q { issue(note: \"mutation\") { id } }"                 false]
   ["query mutationLog { a }"                                      false]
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
                 :url     "{{env.base}}/deals/{{params.id}}[[?v={{params.v}}]]"
                 :headers {"Authorization" "Bearer {{secrets.token}}" "X-Key" "{{request.id}}"}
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
    (testing "nil for a template that doesn't parse or names an unknown placeholder"
      (is (nil? (render/template-names {:method "GET" :url "https://h/{{params.a"})))
      (is (nil? (render/template-names {:method "GET" :url "https://h/x" :headers {"X-A" "{{x}}"}}))))
    (testing "render-request reports the secrets and env values the template names"
      (is (= {:secret-names #{"token"} :env-names #{"base"}}
             (select-keys (render request {"id" 1}) [:secret-names :env-names]))))))

(deftest ^:parallel path-parameter-names-test
  (doseq [[url names]
          [["{{env.base}}/deals/{{params.id}}/discounts"          #{"id"}]
           ["{{env.base}}/deals/{{params.id}}?v={{params.v}}"     #{"id"}]
           ["{{env.base}}/deals[[/{{params.id}}]]?v={{params.v}}" #{"id"}]
           ;; a block is taken as present, so a literal `?` in one ends the path
           ["{{env.base}}/deals[[?v={{params.v}}]]/{{params.id}}" #{}]
           ["{{env.base}}/deals#{{params.id}}"                    #{}]
           ["https://h/{{user.id}}/{{params.a}}{{params.b}}"      #{"a" "b"}]]]
    (testing url
      (is (= names (render/path-parameter-names {:method "GET" :url url :query {"q" "{{params.q}}"}}))))))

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
  (testing "a GET can't have a graphql body, as it can't have any"
    (is (= {[:body] "A GET request can't have a body."}
           (render/request-template-errors {:method "GET" :url "https://h/x" :body {:type "graphql" :query "{ a }"}}))))
  (testing "header names equal ignoring case are refused, keyed by each, as their order would matter"
    (let [message "Header names can't differ only in case: X-A, x-a."]
      (is (= {[:headers :X-A] message [:headers :x-a] message}
             (render/request-template-errors {:method "GET" :url "https://h/x" :headers {:X-A "1" :x-a "2"}}))))
    (is (nil? (render/request-template-errors {:method "GET" :url "https://h/x" :headers {:X-A "1" :X-B "2"}}))))
  (testing "the scheme and host hold only literal text and {{env.*}} placeholders, with every block in but one that
            starts with /, ? or #, and a literal scheme and host are those of an http or https URL"
    (doseq [[url refused?] [["https://api.example.com/{{params.id}}"            false]
                            ["https://api.example.com"                          false]
                            ["{{env.base}}/deals/{{params.id}}"                 false]
                            ["{{env.base}}"                                     false]
                            ["{{env.scheme}}://{{env.host}}:8443/{{params.id}}" false]
                            ["https://user:{{env.pw}}@{{env.host}}/x"           false]
                            ["https://[[{{env.sub}}.]]example.com/x"            false]
                            ["https://api.example.com?q={{params.q}}"           false]
                            ["https://api.example.com#{{params.f}}"             false]
                            ["{{env.base}}?q={{params.q}}"                      false]
                            ["{{env.base}}[[/{{params.id}}]]"                   false]
                            ["{{env.base}}[[?q={{params.q}}]]"                  false]
                            ["https://h/%{{params.a}}"                          false]
                            ["{{env.base}}/x"                                   false]
                            ["https://{{params.host}}/x"                        true]
                            ["https://api.example.com{{params.path}}"           true]
                            ["https://api.example.com:{{params.port}}/x"        true]
                            ["https://[[/{{params.a}}]]{{params.host}}/y"       true]
                            ["https://h[[/{{params.a}}]][[{{params.x}}]]/y"     true]
                            ["{{env.base}}{{params.path}}"                      true]
                            ["{{params.base}}/x"                                true]
                            ["https://{{secrets.host}}/x"                       true]
                            ["http{{params.s}}://api.example.com/x"             true]
                            ["https://[[{{params.sub}}.]]example.com/x"         true]
                            ["https://{{user.email}}@api.example.com/x"         true]
                            ["https://{{config.host}}/x"                        true]
                            ["ftp://h/{{params.a}}"                             true]
                            ["/x/{{params.a}}"                                  true]
                            ["{{env.scheme}}//{{params.host}}/x"                false]
                            ["{{env.a}}/{{params.b}}/x"                         false]]]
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

(deftest ^:parallel config-value-check-test
  (doseq [[value expected] [["plain"            {:text "plain"}]
                            ["\\{{x}}"          {:text "{{x}}"}]
                            ["a }} b ]]"        {:text "a }} b ]]"}]
                            ["{{env.k}}"        {:template true}]
                            ["x{{env.k}}y"      {:template true}]
                            ["{{params.p}}"     {:error "A config value can only hold text and {{env.*}} placeholders."}]
                            ["[[a {{env.k}}]]"  {:error "A config value can only hold text and {{env.*}} placeholders."}]
                            ["{{x}}"            {:error "Unknown placeholder {{x}}."}]]]
    (testing value
      (is (= expected (render/config-value-check value)))))
  (testing "a value that doesn't parse, or holds a character an escape stands for"
    (is (=? {:error #"Invalid template .*"} (render/config-value-check "a {{b")))
    (is (=? {:error #".*U\+E000.*"} (render/config-value-check "a\uE000")))))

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
              text   (:text (render/config-value-check c))]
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

(def ^:private read-template #'render/tokens)

(def ^:private write-template #'render/tokens->template)

(def ^:private text-gen
  "Short text of the characters that the template syntax and its escapes are made of."
  (gen/fmap str/join (gen/vector (gen/elements [\a \\ \{ \} \[ \] \' \space]) 0 6)))

(def ^:private placeholder-gen
  (gen/fmap #(assoc (first (read-template "{{params.p}}")) :k (str "params." (str/join %)))
            (gen/vector (gen/elements [\a \\ \{ \} \[ \]]) 1 5)))

(def ^:private block-gen
  (gen/fmap #(assoc (first (read-template "[[{{params.p}}]]")) :args %)
            (gen/tuple text-gen placeholder-gen text-gen)))

(defn- joined
  "`template-tokens` with adjacent strings joined and empty ones dropped, in blocks too."
  [template-tokens]
  (reduce (fn [acc token]
            (cond
              (= "" token)                               acc
              (and (string? token) (string? (peek acc))) (conj (pop acc) (str (peek acc) token))
              (lib/parsed-optional-param? token)         (conj acc (update token :args joined))
              :else                                      (conj acc token)))
          []
          template-tokens))

(defn- unwritable?
  "Whether `template-tokens` hold what no escape can write: text that ends in a lone `[` before a block, or a block's
  text that ends in a lone `]`."
  [template-tokens]
  (let [template-tokens (joined template-tokens)]
    (or (some (fn [[a b]] (and (string? a) (lib/parsed-optional-param? b) (re-find #"(?:^|[^\[])\[$" a)))
              (partition 2 1 template-tokens))
        (some (fn [token]
                (when (lib/parsed-optional-param? token)
                  (let [last-arg (peek (:args token))]
                    (or (and (string? last-arg) (re-find #"(?:^|[^\]])\]$" last-arg))
                        (unwritable? (:args token))))))
              template-tokens))))

(defspec ^:parallel template-writer-round-trip-test {:num-tests 2000 :seed 20261206}
  (prop/for-all [template-tokens (gen/such-that (complement unwritable?)
                                                (gen/vector (gen/one-of [text-gen placeholder-gen block-gen]) 0 5)
                                                100)]
    (= (joined template-tokens) (joined (read-template (write-template template-tokens))))))

(def ^:private notes-request
  "A template's request whose JSON body holds escapes, in its own text and next to its config values."
  {:method "POST"
   :url    "https://notes.example.com/notes"
   :body   {:type    "json"
            :content {:label  "{{config.label}}"
                      :path   "{{config.dir}}{{params.file}}"
                      :brace  "\\\\{{{params.file}}"
                      :tagged "[[{{config.tag}} {{params.p}}]]"}}})

(deftest ^:parallel fill-config-escapes-test
  (let [config   {"label" "\\{{x}}" "dir" "C:\\files\\" "tag" "a]]b}}"}
        filled   #(render/fill-config notes-request (merge config %) {})
        rendered #(json/decode (body-string (render/render-request %1 {:params %2})))
        body     (rendered (filled {}) {"p" "1" "file" "notes.txt"})]
    (testing "the template's own escaped text before a placeholder renders as text"
      (is (= "\\{notes.txt" (get body "brace"))))
    (testing "a config value's escaped pair renders as text"
      (is (= "{{x}}" (get body "label"))))
    (testing "a config value ending in a backslash, before a placeholder, keeps the backslash"
      (is (= "C:\\files\\notes.txt" (get body "path"))))
    (testing "a config value's lone ]] and }} are text, the ]] escaped where it sits in a block"
      (is (= "[[a\\]]b}} {{params.p}}]]" (get-in (filled {}) [:body :content :tagged])))
      (is (= "a]]b}} 1" (get body "tagged"))))
    (testing "a config value can't name a secret through an escaped placeholder"
      (let [request (filled {"label" "\\{{secrets.other}}"})]
        (is (= "{{secrets.other}}" (get (rendered request {"file" "f"}) "label")))
        (is (= #{} (:secrets (render/template-names request))))))
    (testing "nor through an escaped pair in the name of an env placeholder"
      (is (= {:env #{"a}}{{secrets.other"} :secrets #{}}
             (select-keys (render/template-names (filled {"label" "{{env.a\\}}\\{{secrets.other}}"}))
                          [:env :secrets]))))))

(deftest ^:parallel fill-config-graphql-test
  (let [query   "query Q($team: String!) { team(key: \"{{config.team}}\") {name} }"
        request {:method "POST"
                 :url    "https://h/graphql"
                 :body   {:type      "graphql"
                          :query     query
                          :variables {:team "{{config.team}}" :n "{{config.n}}" :first "{{params.first}}"}}}
        filled  (render/fill-config request {"team" "ENG" "n" 5} {})]
    (testing "the variables are filled in as data, a whole value keeping its type"
      (is (= {:team "ENG" :n 5 :first "{{params.first}}"} (get-in filled [:body :variables]))))
    (testing "the query stays as it is, so a config placeholder in it stays text, and is refused"
      (is (= query (get-in filled [:body :query])))
      (is (contains? (render/request-template-errors filled) [:body :query])))))
