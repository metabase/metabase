(ns metabase.request.schema
  (:require
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

;;; TODO (Cam 8/13/25) -- should this map be closed, that way we can make sure all the keys we might be using are
;;; enumerated here?
(mr/def ::current-user-info
  [:map {:closed true}
   [:metabase-user-id   {:optional true} pos-int?]
   [:is-superuser?      {:optional true} :boolean]
   [:is-data-analyst?   {:optional true} :boolean]
   [:user-locale        {:optional true} [:maybe string?]]
   [:is-group-manager?  {:optional true} :boolean]
   [:settings           {:optional true} [:maybe [:or ms/UserSettings :string]]]
   [:token-scopes       {:optional true} [:maybe [:set [:or :keyword :string]]]]
   [:token-scopes-checked {:optional true} :boolean]
   [:data-app-scoped?     {:optional true} :boolean]
   [:authenticated-via-oauth? {:optional true} :boolean]
   [:embedding/auth-method {:optional true} :string]
   [:previewing-admin-id {:optional true} [:maybe pos-int?]]
   ;; the remote sync worktree that every request of this session works in, nil for a session of no worktree
   [:session-worktree-id {:optional true} [:maybe pos-int?]]
   ;; only API-key auth resolves these two: `:api-key-id` identifies the key itself (for per-key usage analytics),
   ;; and `:api-key-creator-id` is the real human who created the key (distinct from `:metabase-user-id`, the key's
   ;; own synthetic service-account user) — both read off the same auth query rather than looked up again later.
   [:api-key-id         {:optional true} pos-int?]
   [:api-key-creator-id {:optional true} [:maybe pos-int?]]
   [:metabase/authed-oauth-access-token-id {:optional true} [:maybe pos-int?]]])

(mr/def ::multipart-file
  "One `:multipart-params` entry for an uploaded file, as `ring.middleware.multipart-params` builds it."
  [:map {:closed true}
   [:filename     :string]
   [:content-type :string]
   [:tempfile     (ms/InstanceOfClass java.io.File)]
   [:size         :int]])

(mr/def ::cookie-attrs
  "One `:cookies` entry of a request or response: a cookie's value and its attributes."
  [:map {:closed true}
   [:value     {:optional true} :string]
   [:path      {:optional true} :string]
   [:domain    {:optional true} :string]
   [:max-age   {:optional true} :int]
   [:expires   {:optional true} :string]
   [:secure    {:optional true} :boolean]
   [:http-only {:optional true} :boolean]
   [:same-site {:optional true} [:enum :strict :lax :none]]])

(mr/def ::request
  "A Ring request map, including the keys Metabase's own middleware stack adds."
  [:map {:closed true}
   [:server-port             {:optional true} :int]
   [:server-name             {:optional true} :string]
   [:remote-addr             {:optional true} :string]
   [:uri                     {:optional true} :string]
   [:path-info               {:optional true} :string]
   [:query-string            {:optional true} [:maybe :string]]
   [:scheme                  {:optional true} :keyword]
   [:request-method          {:optional true} :keyword]
   [:protocol                {:optional true} :string]
   [:ssl-client-cert         {:optional true} [:maybe (ms/InstanceOfClass java.security.cert.X509Certificate)]]
   [:headers                 {:optional true} [:map-of :string [:maybe :string]]]
   [:body                    {:optional true} [:maybe [:or (ms/InstanceOfClass java.io.InputStream) ms/RingRequestBody]]]
   [:query-params            {:optional true} [:map-of :string [:maybe [:or :string [:sequential :string]]]]]
   [:form-params             {:optional true} [:map-of :string [:or :string [:sequential :string]]]]
   [:multipart-params        {:optional true} [:map-of :string [:or :string ::multipart-file]]]
   [:route-params            {:optional true} ms/RingRequestParams]
   [:cookies                 {:optional true} [:map-of :string ::cookie-attrs]]
   [:route-metadata          {:optional true} [:maybe :metabase.api.macros/route-metadata]]
   ;; accumulated by `metabase.api.util.handlers/route-map-handler` as routing descends; consumed by
   ;; `metabase.api.macros/request-route-prefix` to reconstruct the matched route's template.
   [:route-prefix            {:optional true} [:maybe :string]]
   ;; the reconstructed Clout pattern of the endpoint that matched, e.g. `/api/card/:id` — see
   ;; `metabase.api.macros/route-template`.
   [:route-template          {:optional true} [:maybe :string]]
   ;; a `volatile!` middleware running above the routing tree can install so it learns which route
   ;; template matched, even for a response built from an exception — see
   ;; `metabase.api.macros/route-template-carrier-key`.
   [:metabase.api.macros/route-template-carrier {:optional true} [:maybe (ms/InstanceOfClass clojure.lang.Volatile)]]
   [:compojure/path          {:optional true} :string]
   [:compojure/route-context {:optional true} [:maybe :string]]
   [:context                 {:optional true} [:maybe :string]]
   [:character-encoding      {:optional true} [:maybe :string]]
   [:content-type            {:optional true} [:maybe :string]]
   [:content-length          {:optional true} [:maybe :int]]
   [:params                  {:optional true} ms/RingRequestParams]
   [:metabase-session-key    {:optional true} [:maybe :string]]
   [:metabase-session-type   {:optional true} [:maybe :keyword]]
   [:anti-csrf-token         {:optional true} [:maybe :string]]
   [:metabase-user-id        {:optional true} [:maybe :int]]
   [:metabase-request-id     {:optional true} [:maybe :string]]
   [:request-id              {:optional true} [:maybe [:or :uuid :string]]]
   [:browser-id              {:optional true} [:maybe :string]]
   [:static-metabase-api-key {:optional true} [:maybe :string]]
   [:nonce                   {:optional true} [:maybe :string]]
   [:is-superuser?           {:optional true} :boolean]
   [:is-data-analyst?        {:optional true} :boolean]
   [:is-group-manager?       {:optional true} :boolean]
   ;; see `::current-user-info`; `:preview-token-refused?` means no active preview session was found for the token
   [:previewing-admin-id     {:optional true} [:maybe pos-int?]]
   [:preview-token-refused?  {:optional true} :boolean]
   [:session-worktree-id     {:optional true} [:maybe pos-int?]]
   [:user-locale             {:optional true} [:maybe :string]]
   [:embedding/auth-method   {:optional true} [:maybe :string]]
   [:metabase/authed-session-key-hash {:optional true} [:maybe :string]]
   ;; only API-key auth resolves these two — see `::current-user-info`.
   [:api-key-id              {:optional true} [:maybe :int]]
   [:api-key-creator-id      {:optional true} [:maybe :int]]
   [:metabase/authed-oauth-access-token-id {:optional true} [:maybe :int]]
   [:token-exchange?         {:optional true} :boolean]
   [:metabase.server.middleware.offset-paging/limit  {:optional true} [:maybe :int]]
   [:metabase.server.middleware.offset-paging/offset {:optional true} [:maybe :int]]
   [:metabase.server.middleware.isolated-origin/isolated-origin? {:optional true} :boolean]
   [:accept                  {:optional true} [:maybe :string]]
   [:redirect-strategy       {:optional true} [:maybe :keyword]]
   [:method                  {:optional true} [:maybe :keyword]]
   [:compojure/route         {:optional true} [:maybe [:tuple :keyword :string]]]
   [:remember                {:optional true} [:maybe :string]]
   [:slack/validated?        {:optional true} :boolean]
   ;; The Metabot reply that the query of this request draws a chart for, checked by
   ;; `metabase.metabot.query-run-link/+query-run-link`.
   [:metabot/query-run-link  {:optional true} [:maybe
                                               [:map {:closed true}
                                                [:metabot-conversation-id :string]
                                                [:metabot-message-id      {:optional true} :int]
                                                [:metabot-rerun?          :boolean]]]]
   [:token-scopes            {:optional true} [:maybe [:set [:or :keyword :string]]]]
   [:token-scopes-checked    {:optional true} :boolean]
   [:authenticated-via-oauth? {:optional true} :boolean]
   [:data-app-scoped?        {:optional true} :boolean]
   [:mcp-ui-session-id       {:optional true} [:maybe :string]]
   [:mcp-ui-credential       {:optional true} [:maybe
                                               [:map {:closed true}
                                                [:v            :int]
                                                [:uid          :int]
                                                [:sid          :string]
                                                [:tid          :int]
                                                [:exp          :int]
                                                [:scp          {:optional true} [:sequential :string]]
                                                [:unr          {:optional true} :boolean]
                                                [:token-scopes {:optional true} [:maybe [:set [:or :string :keyword]]]]]]]])
