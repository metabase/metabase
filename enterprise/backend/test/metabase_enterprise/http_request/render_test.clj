(ns metabase-enterprise.http-request.render-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.test-util :refer [thrown]]
   [metabase-enterprise.http-request.render :as render]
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
   ;; what `request-template-errors` finds: the same host message
   [[{:method "GET" :url "https://{{params.h}}/x"} {"h" "h"} {}
     {:error-code "invalid-parameters" :message "The scheme and host of the URL must be literal or come from variables."}]]))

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
                        :body   {:type "text" :content "{{params.t}} {{action.entity_id}}"}})))))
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

(deftest ^:parallel config-value-check-test
  (doseq [[value expected] [["plain"            {:text "plain"}]
                            ["a }} b ]]"        {:error "A config value can only hold text and {{env.*}} placeholders."}]
                            ["{{env.k}}"        {:template true}]
                            ["x{{env.k}}y"      {:template true}]
                            ["{{params.p}}"     {:error "A config value can only hold text and {{env.*}} placeholders."}]
                            ["[[a {{env.k}}]]"  {:error "A config value can only hold text and {{env.*}} placeholders."}]
                            ["{{x}}"            {:error "Unknown placeholder {{x}}."}]]]
    (testing value
      (is (= expected (render/config-value-check value)))))
  (testing "a value that doesn't parse"
    (is (=? {:error #"Invalid template .*"} (render/config-value-check "a {{b")))))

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
