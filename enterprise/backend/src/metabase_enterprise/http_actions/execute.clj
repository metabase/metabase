(ns metabase-enterprise.http-actions.execute
  "Running an HTTP action, from the result cache when it declares one, within each user's upstream budget and unless its
  upstream asked to wait, and testing one."
  (:require
   [metabase-enterprise.http-actions.cache :as http-cache]
   [metabase-enterprise.http-actions.db :as http-actions.db]
   [metabase-enterprise.http-actions.limits :as limits]
   [metabase-enterprise.http-actions.parameter :as parameter]
   [metabase-enterprise.http-actions.resolve :as resolve]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.core :as actions :refer [check-enabled]]
   [metabase.actions.schema :as actions.schema]
   [metabase.api.common :as api]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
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

(defn- not-allowed []
  (ex-info (tru "This action can''t be run here.") {:status-code 403 :error-code "not-allowed"}))

(defn- check-grant
  "Throws a 403 `not-allowed` unless there is a current user and `opts` hold a grant: `:data-app` with a saved app, or
  `:dev-preview` or `:admin-test`, which only the endpoints that check them set."
  [{:keys [http-grant data-app]}]
  ;; never `api/*is-superuser?*`: the public endpoints run as an admin
  (when-not (and api/*current-user-id*
                 (case http-grant
                   :data-app                  (some? (:id data-app))
                   (:dev-preview :admin-test) true
                   false))
    (throw (not-allowed))))

(defn- metered?
  "Whether the calls of `opts`, [[execute!]]'s, count against the limits: the admin test's don't."
  [{:keys [http-grant]}]
  (not= :admin-test http-grant))

(defn- current-user
  "The current user as an identity request names them: `groups` are the names of their groups."
  []
  (let [{:keys [id email first_name last_name]} @api/*current-user*]
    {:id         id
     :email      email
     :first_name first_name
     :last_name  last_name
     :groups     (http-actions.db/user-group-names id)}))

(defn- refresh?
  "Whether `opts`, [[execute!]]'s, skip the stored result: `:fresh?`, which only a superuser may ask."
  [{:keys [fresh?]}]
  ;; never `api/*is-superuser?*`: the public endpoints run as an admin
  (boolean (and fresh? (:is_superuser @api/*current-user*))))

(defn- cache-scope
  "Who calls, as far as the cache key needs it: the `claims` of the identity the call sends, which the upstream may
  answer on; the id of `user` when `names`, the request's placeholders, name the user; otherwise nil."
  [claims names user]
  (cond
    claims              claims
    (seq (:user names)) (:id user)))

(defn- call!
  "Run the call of the HTTP `action` that the map describes: `{:result}`, or with `ttl`, the seconds its definition
  keeps a result for, what [[http-cache/fetch!]] answers. [[http-request/prepare]] readies every call from `ctx`,
  signing the identity of `user` with `identity-claims`, before the stored result may answer it. One the stored result
  doesn't answer is refused while the action is held back and charged to the upstream budget, and a response that says
  when to retry holds the action back; `opts` are [[execute!]]'s. `trace`, a volatile or nil, gets what
  [[http-request/prepare]] and [[http-request/call!]] record."
  [{:keys [action opts definition ctx secrets user names identity-claims ttl trace]}]
  (let [{:keys [request response]} definition
        metered   (metered? opts)
        prepared  (http-request/prepare request ctx (merge identity-claims {:secrets secrets :user user :trace trace}))
        upstream! #(when metered
                     (limits/check-hold! (:id action))
                     (limits/charge-upstream!))
        send!     #(http-request/call! prepared response {:on-retry-after (when metered (partial limits/hold! (:id action)))
                                                          :trace          trace})]
    (if ttl
      (http-cache/fetch! (http-cache/cache-key (:id action) (:rendered prepared) response
                                               (cache-scope (:claims prepared) names user))
                         ttl
                         {:fresh?         (refresh? opts)
                          :invalidated-at (:cache_invalidated_at action)
                          :on-miss!       upstream!}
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
  a user who isn't an admin. Its `:retry-after`, which isn't in the body, is kept for the endpoint's header."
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
  "Throws a 400 `not-cacheable` for a read hook's call, `opts` with `:read?`, of an action whose `definition` keeps no
  result: an app built while it did reads it on every render, which an action that may now write mustn't serve."
  [definition {:keys [read?]}]
  (when (and read? (not (resolve/cache-ttl-seconds definition)))
    (throw (ex-info (tru "This action doesn''t cache its result, so it can''t run as a read.")
                    {:status-code 400 :error-code "not-cacheable"}))))

(defn- execute-traced!
  "[[execute!]], recording in `trace`, a volatile or nil, what [[call!]] records."
  [action request-parameters {:keys [http-grant data-app client-request-id] :as opts} trace]
  (check-enabled)
  (check-grant opts)
  (try
    (let [{:keys [definition env-defaults]} (resolve/resolve-action action)
          {:keys [parameters request]}      definition
          _          (check-cacheable definition opts)
          values     (parameter/request-values parameters request-parameters (http-request/path-parameter-names request))
          user       (current-user)
          id         (request-id (:id user) (when (= :data-app http-grant) client-request-id))
          names      (http-request/template-names request)
          secrets    (http-request/secret-values (:secrets names))
          ;; the admin test shows the raw response, which no stored result keeps
          ttl        (when (metered? opts) (resolve/cache-ttl-seconds definition))
          supplied   (select-keys values (keys request-parameters))
          called     (actions/with-audited-execution
                       {:action       :http-action/execute
                        :action-id    (:id action)
                        :dashboard-id (:dashboard-id opts)
                        :database-id  nil
                        :user-id      (:id user)
                        :context      (:context opts :action-execute)
                        :native?      false
                        :template     {:type :internal, :action :http-action/execute, :action-id (:id action)}
                        :inputs       (if (seq supplied) [supplied] [])}
                       (fn [{:keys [outcome]}]
                         {:cache_hit (= :hit outcome)})
                       (call! {:action          action
                               :opts            opts
                               :definition      definition
                               :ctx             {:params  values
                                                 :user    (update-keys user u/qualified-name)
                                                 :env     (merge env-defaults (http-request/env-values (:env names)))
                                                 :secrets (update-vals secrets :value)
                                                 :request {"id" id}
                                                 :app     {"slug" (:slug data-app) "entity_id" (:entity_id data-app)}
                                                 :action  {"entity_id" (:entity_id action)}
                                                 :config  {}}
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

(defn execute!
  "Run the HTTP `action` with `request-parameters`, the caller's values by parameter slug, and return the `result`
  fields its response declares, by name. `opts` are those of [[metabase.actions.execution/execute-action!]].

  The call runs only under the grant in `:http-grant` that the endpoint that checked it set: `:data-app`, with the app
  in `:data-app`, `:dev-preview` or `:admin-test`. Under `:data-app`, the `X-Metabase-Request-Id` header in
  `:client-request-id` makes the [[request-id]]; the others get a fresh one per call. Each call that gets past its
  parameters records one audit row, with `cache_hit` true when the stored result answered it.

  An action whose response declares a cache answers from the result a call with the same key stored, as
  [[http-cache/fetch!]] says, except under `:admin-test`; `:fresh?` skips it for a superuser. Its result then carries
  what [[http-cache/cache-headers]] answers in its metadata. `:read?`, a read hook's call, is refused for an action
  that doesn't cache.

  Throws a 402 without the data apps feature, and otherwise an `ex-info` with `{:status-code :error-code}` and
  `:upstream-status` or `:errors` where they apply: a 403 `not-allowed` without a grant, a 400 `invalid-parameters`, a
  400 `not-cacheable`, a 400 `not-configured` or `host-not-allowed`, whose message is generic for a user who isn't an
  admin, a 429 `too-many-requests` over the upstream budget or while the action is held back, or an upstream error of
  [[metabase-enterprise.http-request.core/send!]] or [[metabase-enterprise.http-request.core/map-response]]."
  [action request-parameters opts]
  (execute-traced! action request-parameters opts nil))

(defn- utf-8-string ^String [^bytes body-bytes]
  (String. body-bytes StandardCharsets/UTF_8))

(defn- traced-run
  "What a test run shows of `trace` and `outcome`, its result or error: the request as sent, the raw response when one
  arrived, every value to mask masked."
  [{:keys [rendered identity response mask-values]} outcome]
  (http-request/mask
   (cond-> (assoc outcome :request {:method  (u/upper-case-en (name (:method rendered)))
                                    :url     (:url rendered)
                                    :headers (http-request/request-headers rendered identity)
                                    :body    (some-> (:body-bytes rendered) utf-8-string)})
     response (assoc :response {:status    (:status response)
                                :headers   (:headers response)
                                :body      (utf-8-string (:body-bytes response))
                                :truncated (:truncated? response)}))
   mask-values))

(mu/defn test-http-action! :- ::http-actions.schema/http-action.test-run
  "Run the HTTP `action`, saved or a draft without an `:id`, with `request-parameters`, and show what happened on the
  wire: the request as sent, the raw response when one arrived, and the `result` fields, or the `error`, `{message,
  error-code, failure-condition?}`, when the request failed once rendered, `failure-condition` being the `{index path}`
  of the response's `failure_when` condition that a success status matched. Every value of a secret it uses, and the
  identity it sends, is masked.

  It backs the test of an action in its editor, which needs the upstream's real status, headers and body to write the
  response paths. [[execute!]], and [[metabase.actions.execution/execute-action!]] above it, return only the result,
  as app code calls them, so this runs the same steps, with the same grant check, and keeps what they saw.

  Only a caller that has checked that the current user is a superuser passes `opts` with `{:http-grant :admin-test}`;
  without that grant, or without a current user, it throws a 403 `not-allowed`. A draft is checked next, as
  [[resolve/validate!]] checks a write, but for its name. Throws what [[execute!]] throws when the request can't be
  rendered, and a 400 on a workspace instance, which runs no action."
  [action             :- [:or ::actions.schema/action ::http-actions.schema/http-action.draft]
   request-parameters :- [:maybe ::actions.schema/execute-parameter-values]
   ;; any keyword, so that another grant is refused here rather than by this schema, which production doesn't check
   opts               :- [:maybe [:map {:closed true}
                                  [:http-grant {:optional true} [:maybe :keyword]]]]]
  (when-not (= :admin-test (:http-grant opts))
    (throw (not-allowed)))
  (workspaces/check-not-in-workspace-mode! "Actions")
  (when-not (:id action)
    (resolve/check-draft action))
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
