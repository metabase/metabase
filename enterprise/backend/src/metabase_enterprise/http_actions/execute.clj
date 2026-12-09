(ns metabase-enterprise.http-actions.execute
  "Running an HTTP action, from the result cache when it declares one, within each user's upstream budget and unless its
  upstream asked to wait, and testing one."
  (:require
   [buddy.core.codecs :as codecs]
   [clojure.string :as str]
   [metabase-enterprise.http-actions.cache :as http-cache]
   [metabase-enterprise.http-actions.limits :as limits]
   [metabase-enterprise.http-actions.parameter :as parameter]
   [metabase-enterprise.http-actions.resolve :as resolve]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.core :as actions]
   [metabase.actions.schema :as actions.schema]
   [metabase.api.common :as api]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.users.core :as users]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.workspaces.core :as workspaces])
  (:import
   (clojure.lang ExceptionInfo)
   (java.nio.charset StandardCharsets)
   (java.util UUID)))

(set! *warn-on-reflection* true)

(defn request-id
  "The `{{request.id}}` of a call by the user with `user-id`: a name-based UUID of `<user-id>:<client UUID>`, the client
  UUID being `client-request-id`, the `X-Metabase-Request-Id` header, when that is a canonical 8-4-4-4-12 UUID, and a
  fresh one otherwise.
  One logical submission, retried, keeps its id, and no two users share one."
  [user-id client-request-id]
  (let [client (or (when (u/uuid-string? client-request-id) (parse-uuid client-request-id))
                   (random-uuid))]
    (str (UUID/nameUUIDFromBytes (.getBytes (str user-id ":" client) StandardCharsets/UTF_8)))))

(defn not-allowed
  "A 403 `not-allowed` for a call of an HTTP action without a grant."
  []
  (http-request/error 403 "not-allowed" (tru "This action can''t be run here.")))

(defn- check-grant
  "Throws a 403 `not-allowed` unless there is a current user and `opts` hold a grant: `:data-app` with a saved app, or
  `:dev-run` or `:admin-test`, which only the endpoints that check them set."
  [{:keys [http-grant data-app]}]
  ;; never `api/*is-superuser?*`: the public endpoints run as an admin
  (when-not (and api/*current-user-id*
                 (case http-grant
                   :data-app              (some? (:id data-app))
                   (:dev-run :admin-test) true
                   false))
    (throw (not-allowed))))

(defn- metered?
  "Whether the calls of `opts`, [[execute!]]'s, count against the limits: the admin test's don't."
  [{:keys [http-grant]}]
  (not= :admin-test http-grant))

(defn- cached?
  "Whether the calls of `opts`, [[execute!]]'s, read and write the result cache: the admin test's show the raw response,
  which no stored result keeps, and a dev run's run a definition as it is being written."
  [{:keys [http-grant]}]
  (not (#{:admin-test :dev-run} http-grant)))

(defn- current-user
  "The current user as an identity request names them, with `groups`, the names of their groups, only when `groups?`.
  `tenant_id` comes from the user read from the app DB for this request, never from the caller."
  [groups?]
  (let [{:keys [id email first_name last_name tenant_id]} @api/*current-user*]
    (cond-> {:id         id
             :email      email
             :first_name first_name
             :last_name  last_name
             :tenant_id  tenant_id}
      groups? (assoc :groups (users/user-group-names id)))))

(defn- call!
  "Run the call of the HTTP `action` that the map describes: `{:result}`, or with `ttl`, what [[http-cache/fetch!]]
  answers. A call the stored result doesn't answer is refused while the action is held back, is charged to the upstream
  budget, and holds the action back when its response says when to retry. `trace`, a volatile or nil, gets what
  [[http-request/prepare]] and [[http-request/call!]] record."
  [{:keys [action opts definition ctx secrets user names identity-claims ttl trace]}]
  (let [{:keys [request response]} definition
        metered   (metered? opts)
        prepared  (http-request/prepare request ctx (merge identity-claims {:secrets secrets :user user :trace trace}))
        upstream! #(when metered
                     (limits/check-hold! (:entity_id action))
                     (limits/charge-upstream!))
        send!     #(try
                     (http-request/call! prepared response {:trace trace})
                     (catch ExceptionInfo e
                       (when-let [seconds (and metered (:retry-after (ex-data e)))]
                         (limits/hold! (:entity_id action) seconds))
                       (throw e)))]
    (if ttl
      (http-cache/fetch! (http-cache/cache-key (:id action) (:rendered prepared) response
                                               ;; who calls, as far as the upstream may tell them apart, and the last
                                               ;; clear, so that a clear changes the key on every node at once
                                               [(or (:claims prepared) (when (seq (:user names)) (:id user)))
                                                (:cache_invalidated_at action)])
                         ttl
                         ;; never `api/*is-superuser?*`: the public endpoints run as an admin
                         {:fresh?   (and (:fresh? opts) (:is_superuser @api/*current-user*))
                          :on-miss! upstream!}
                         send!)
      (do (upstream!)
          {:result (send!)}))))

(def ^:private viewer-messages
  "What a user who isn't an admin reads in place of the message of an error with each code, which names what is set up
  on the instance."
  {"not-configured"   (deferred-tru "This action isn''t set up on this instance.")
   "host-not-allowed" (deferred-tru "This action calls a host that this instance doesn''t allow.")})

(defn- client-error
  "`e`, an error with an `:error-code`, as the execute endpoints answer it, with the message of [[viewer-messages]] for
  a user who isn't an admin. Its `:retry-after` is kept for the endpoint, which answers it as a header and in the body."
  [^ExceptionInfo e]
  (let [{:keys [error-code] :as data} (ex-data e)
        message (if-let [generic (and (not api/*is-superuser?*) (viewer-messages error-code))]
                  (str generic)
                  (ex-message e))]
    ;; `e` is the cause for the server log; the API error handling sends no cause of a non-500 error
    (ex-info message
             (-> (select-keys data [:status-code :error-code :upstream-status :errors :retry-after])
                 (assoc :message message :response/keys #{:upstream-status}))
             e)))

(defn- check-cacheable
  "Throws a 400 `not-cacheable` for a read hook's call, `opts` with `:read?`, of an action that keeps no result: an app
  built while it did reads it on every render, which an action that may now write mustn't serve."
  [definition {:keys [read?]}]
  (when (and read? (not (get-in definition [:response :cache])))
    (throw (http-request/error 400 "not-cacheable"
                               (tru "This action doesn''t cache its result, so it can''t run as a read.")))))

(defn- execute-traced!
  "[[execute!]], recording in `trace`, a volatile or nil, what [[call!]] records."
  [action request-parameters {:keys [http-grant data-app client-request-id] :as opts} trace]
  (check-grant opts)
  (try
    (let [{:keys [definition variable-defaults]}      (resolve/resolve-action action)
          {:keys [service parameters request]} definition
          _          (check-cacheable definition opts)
          values     (parameter/request-values parameters request-parameters (http-request/path-parameter-names request))
          names      (http-request/template-names request)
          user       (current-user (or (contains? (:user names) "groups") (:sign_identity request)))
          id         (request-id (:id user) (when (= :data-app http-grant) client-request-id))
          secrets    (http-request/secret-values service (:secrets names))
          ttl        (when (cached? opts) (get-in definition [:response :cache :ttl_seconds]))
          supplied   (select-keys values (keys request-parameters))
          called     (actions/with-audited-execution
                       {:action       :http-action/execute
                        :action-id    (:id action)
                        :dashboard-id nil
                        :database-id  nil
                        :user-id      (:id user)
                        :context      :action-execute
                        :native?      false
                        :template     {:type :internal, :action :http-action/execute, :action-id (:id action)}
                        :inputs       (if (seq supplied) [supplied] [])}
                       (fn [{:keys [outcome]}]
                         {:cache_hit (= :hit outcome)})
                       (call! {:action          action
                               :opts            opts
                               :definition      definition
                               :ctx             {:params    values
                                                 :user      (update-keys user u/qualified-name)
                                                 :variables (merge (select-keys variable-defaults (:variables names))
                                                                   (http-request/variable-values service (:variables names)))
                                                 :secrets   (update-vals secrets :value)
                                                 :request   {"id" id}
                                                 :app       {"slug" (:slug data-app) "entity_id" (:entity_id data-app)}
                                                 :action    {"entity_id" (:entity_id action)}}
                               :secrets         secrets
                               :user            user
                               :names           names
                               :identity-claims {:app (:slug data-app) :action (:entity_id action) :request-id id}
                               :ttl             ttl
                               :trace           trace}))]
      (if ttl
        (http-cache/marked-result called ttl)
        (:result called)))
    (catch ExceptionInfo e
      (throw (if (:error-code (ex-data e)) (client-error e) e)))))

(defenterprise execute!
  "Run the HTTP `action` with `request-parameters` under the `:http-grant` in `opts` that its endpoint checked, and
  return the `result` fields its response declares, from the result cache when it declares one (never under
  `:admin-test` or `:dev-run`; `:fresh?` skips it for a superuser). Each call past its parameters records one audit
  row. Throws a 403 `not-allowed`, a 400 `invalid-parameters`, `not-cacheable`, `not-configured` or `host-not-allowed`
  (generic for a non-admin), a 429 `too-many-requests`, a 400 `upstream-rejected`, a 502 `upstream-unavailable`,
  `upstream-invalid-response` or `upstream-response-too-large`, or a 504 `upstream-timeout`, with `:upstream-status`,
  `:errors` or `:retry-after` where they apply."
  :feature :data-apps
  [action request-parameters opts]
  (execute-traced! action request-parameters opts nil))

(defn- media-type
  "The media type the `Content-Type` in `headers` names, in lower case and without its parameters, or nil."
  [headers]
  (some (fn [[header-name value]]
          (when (= "content-type" (u/lower-case-en header-name))
            (-> (if (sequential? value) (first value) value) (str/split #";" 2) first str/trim u/lower-case-en
                not-empty)))
        headers))

(defn- shown-body
  "The message body `body-bytes`, sent with `headers`, as a test run shows it: `{:body :content_type}`, masked. A whole
  body of a JSON media type is its JSON value, with the content type `application/json`. Any other body is its text,
  with its media type, but JSON that was cut or doesn't parse is `text/plain`."
  [^bytes body-bytes headers truncated? mask-values]
  (if (nil? body-bytes)
    {:body nil :content_type nil}
    ;; masked before parsing, so a secret in a number or a key is masked as it was written
    (let [text  (http-request/mask (codecs/bytes->str body-bytes) mask-values)
          type  (media-type headers)
          json? (and (some? type) (or (= "application/json" type) (str/ends-with? type "+json")))
          value (when (and json? (not truncated?) (not (str/blank? text)))
                  (try
                    {:value (json/decode-document text)}
                    (catch Exception _ nil)))]
      (cond
        value {:body (:value value) :content_type "application/json"}
        json? {:body text :content_type "text/plain"}
        :else {:body text :content_type type}))))

(defn- traced-run
  "What a test run shows of `trace` and `outcome`, its result or error: the request as sent, the raw response when one
  arrived, every value to mask masked."
  [{:keys [rendered identity response mask-values]} outcome]
  (let [request-headers (http-request/request-headers rendered identity)]
    (http-request/mask
     (cond-> (assoc outcome :request (merge {:method  (u/upper-case-en (name (:method rendered)))
                                             :url     (:url rendered)
                                             :headers request-headers}
                                            (shown-body (:body-bytes rendered) request-headers false mask-values)))
       response (assoc :response (merge {:status    (:status response)
                                         :headers   (:headers response)
                                         :truncated (:truncated? response)}
                                        (shown-body (:body-bytes response) (:headers response) (:truncated? response)
                                                    mask-values))))
     mask-values)))

(mu/defn test-http-action! :- ::http-actions.schema/http-action.test-run
  "Run the HTTP `action`, saved or a draft, as [[execute!]] does, and show what happened on the wire: the request as
  sent, the raw response, and the `result`, or the `error` once the request rendered, with the `failure_when`
  condition a success status matched, secrets and identity masked. Only a superuser's caller passes
  `{:http-grant :admin-test}`; any other grant gets a 403."
  [action             :- [:or ::actions.schema/action ::http-actions.schema/http-action.draft]
   request-parameters :- [:maybe ::actions.schema/execute-parameter-values]
   ;; any keyword, so that another grant is refused here rather than by this schema, which production doesn't check
   opts               :- [:maybe [:map {:closed true}
                                  [:http-grant {:optional true} [:maybe :keyword]]]]]
  (when-not (= :admin-test (:http-grant opts))
    (throw (not-allowed)))
  (workspaces/check-not-in-workspace-mode! "Actions")
  (let [trace   (volatile! nil)
        outcome (try
                  {:result (execute-traced! action request-parameters opts trace)}
                  (catch ExceptionInfo e
                    (if (and (:rendered @trace) (:error-code (ex-data e)))
                      ;; the condition is only on the cause, as [[client-error]] keeps only what an app gets
                      {:error (merge (select-keys (ex-data e) [:message :error-code])
                                     (select-keys (ex-data (ex-cause e)) [:failure-condition]))}
                      (throw e))))]
    (traced-run @trace outcome)))
