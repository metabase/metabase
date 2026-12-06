(ns metabase-enterprise.http-request.core
  (:require
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.identity]
   [metabase-enterprise.http-request.mask]
   [metabase-enterprise.http-request.render]
   [metabase-enterprise.http-request.response :refer [map-response]]
   [metabase-enterprise.http-request.send :refer [check-secret-origins!]]
   [metabase.util.malli :as mu]
   [potemkin :as p]))

(p/import-vars
 [metabase-enterprise.http-request.identity
  identity-setup-errors
  sign-identity]
 [metabase-enterprise.http-request.mask
  mask]
 [metabase-enterprise.http-request.render
  config-value-check
  fill-config
  path-parameter-names
  render-request
  request-template-errors
  template-names
  write-reason]
 [metabase-enterprise.http-request.response
  effective-response]
 [metabase-enterprise.http-request.send
  allowed-origin?
  error
  origin
  request-headers
  send!])

(def ^:private default-timeout-ms 10000)

(defn prepare
  "`request-template` readied for a call from `ctx` before anything is sent or a stored result answers it: rendered,
  its identity signed when it has `:sign_identity`, and each secret's origin checked, as `{:rendered :identity :claims
  :secrets :timeout-ms}`. `opts` holds the `:secrets` it names and what [[sign-identity]] signs; its `:trace`, a
  volatile or nil, gets `:rendered`, `:mask-values` and `:identity` as they are made, so a test run shows a request that
  signing or an origin refused."
  [request-template ctx {:keys [secrets trace] :as opts}]
  (let [rendered (render-request request-template ctx)
        _        (when trace (vswap! trace assoc :rendered rendered :mask-values (map :value (vals secrets))))
        signed   (when (:sign_identity request-template)
                   (sign-identity (merge (select-keys opts [:user :app :action :request-id])
                                         (select-keys rendered [:method :url]))))]
    (when (and trace signed)
      (vswap! trace #(-> % (assoc :identity (:token signed)) (update :mask-values conj (:token signed)))))
    (check-secret-origins! rendered secrets)
    {:rendered   rendered
     :identity   (:token signed)
     :claims     (:claims signed)
     :secrets    secrets
     :timeout-ms (:timeout_ms request-template default-timeout-ms)}))

(defn call!
  "Send `prepared`, as [[prepare]] returns it, and return the `result` that `response-spec` maps the response to.
  `opts`: `:trace`, a volatile or nil, which gets the raw `:response`."
  [{:keys [rendered identity secrets timeout-ms]} response-spec {:keys [trace]}]
  (let [response (send! rendered (cond-> {:timeout-ms timeout-ms :secrets secrets}
                                   identity (assoc :identity-header identity)))]
    (when trace (vswap! trace assoc :response response))
    (:result (map-response response-spec response (map :value (vals secrets))))))

(defmulti usages
  "The names of the secrets and env values that `consumer`, the keyword of a module whose items send HTTP requests,
  uses, each with the items that use it: `{:secrets {name [{:id :name}]} :env {name [{:id :name :default?}]}}`, an env
  item's `:default` being what it falls back to while the env value isn't set. Each consumer implements it for its own
  keyword; nothing stores the references, so a name may be used and not set."
  {:arglists '([consumer])}
  identity)

(defn all-usages
  "What every consumer of [[usages]] answers, merged: each name with the items of every consumer that use it."
  []
  (transduce (map usages)
             (partial merge-with (partial merge-with into))
             {}
             (keys (methods usages))))

(def ^:private Names
  [:or [:set :string] [:sequential :string]])

(defn- exactly-named
  "The rows `select` returns for `names`, as a vector, named exactly one of them, as the app DB may compare names
  ignoring case (MySQL does). A row is a name or a map with its `:name`. No statement runs for no names."
  [names select]
  (let [names (set names)]
    (when (seq names)
      (filter #(names (if (string? %) % (:name %))) (select (vec names))))))

(mu/defn secret-values :- [:map-of :string [:map {:closed true}
                                            [:value         :string]
                                            [:allowed_hosts [:sequential :string]]]]
  "The value and allowed hosts of each secret named exactly one of `names`, by name. Only the sender of HTTP requests
  reads them."
  [names :- Names]
  (into {}
        (map (fn [{secret-name :name :keys [value allowed_hosts]}]
               [secret-name {:value value :allowed_hosts allowed_hosts}]))
        (exactly-named names (partial http-request.db/rows-with-values :model/HttpRequestSecret))))

(mu/defn set-names :- [:map {:closed true}
                       [:secrets [:set :string]]
                       [:env     [:set :string]]]
  "Which of `names`, the names of secrets and env values as `{:secrets names :env names}`, this instance has set, in
  the same shape, matching names exactly. Reads no value, and runs one statement for each kind it is given names of."
  [{:keys [secrets env]} :- [:map {:closed true}
                             [:secrets {:optional true} Names]
                             [:env     {:optional true} Names]]]
  {:secrets (set (exactly-named secrets #(http-request.db/stored-names :model/HttpRequestSecret %)))
   :env     (set (exactly-named env #(http-request.db/stored-names :model/HttpRequestEnv %)))})

(mu/defn env-values :- [:map-of :string :string]
  "The value of each env value named exactly one of `names`, by name."
  [names :- Names]
  (into {} (map (juxt :name :value)) (exactly-named names (partial http-request.db/rows-with-values :model/HttpRequestEnv))))
