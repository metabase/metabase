(ns metabase-enterprise.http-request.core
  (:require
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.identity]
   [metabase-enterprise.http-request.mask]
   [metabase-enterprise.http-request.models]
   [metabase-enterprise.http-request.problems]
   [metabase-enterprise.http-request.render]
   [metabase-enterprise.http-request.response :refer [map-response]]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase-enterprise.http-request.send :refer [check-secret-origins]]
   [metabase-enterprise.http-request.service]
   [metabase-enterprise.http-request.usages]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [potemkin :as p]))

(p/import-vars
 [http-request.db
  services]
 [metabase-enterprise.http-request.identity
  identity-setup-errors
  sign-identity]
 [metabase-enterprise.http-request.mask
  mask]
 [metabase-enterprise.http-request.models
  sync-used-names!]
 [metabase-enterprise.http-request.problems
  problem-errors
  schema-problems
  without-undeclared-keys]
 [metabase-enterprise.http-request.render
  path-parameter-names
  render-request
  request-template-errors
  template-names
  write-reason]
 [metabase-enterprise.http-request.response
  effective-response]
 [metabase-enterprise.http-request.send
  error
  request-headers
  send!]
 [metabase-enterprise.http-request.service
  service-problems
  setup-reasons]
 [metabase-enterprise.http-request.usages
  all-service-usages
  all-usages
  ids-by-name
  service-usages
  usages])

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
    (check-secret-origins rendered secrets)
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

(mu/defn services-by-entity-id :- [:map-of ms/NanoIdString ::http-request.schema/service]
  "The services of the worktree this thread works in whose entity id is one of `entity-ids`, by entity id, read in one
  statement."
  [entity-ids :- [:or [:set ms/NanoIdString] [:sequential ms/NanoIdString]]]
  (into {} (map (juxt :entity_id identity)) (http-request.db/services-with-entity-ids (vec (set entity-ids)))))

(defn- exactly-named
  "The rows of `model` of the service with `service-eid` that have a value and are named exactly one of `names`, as the
  app DB may compare names ignoring case (MySQL does), with their values. No statement runs for no names."
  [model service-eid names]
  (let [names (set names)]
    (when (seq names)
      (filter #(names (:name %)) (http-request.db/service-rows-named model [service-eid] (vec names) {:values? true})))))

(mu/defn secret-values :- [:map-of :string [:map {:closed true}
                                            [:value         :string]
                                            [:allowed_hosts [:sequential :string]]]]
  "The value and allowed hosts of each secret of the service with `service-eid` named exactly one of `names`, by name.
  Only the sender of HTTP requests reads them."
  [service-eid :- ms/NanoIdString
   names       :- ::http-request.schema/names]
  (into {}
        (map (fn [{secret-name :name :keys [value allowed_hosts]}]
               [secret-name {:value value :allowed_hosts allowed_hosts}]))
        (exactly-named :model/HttpRequestSecret service-eid names)))

(mu/defn variable-values :- [:map-of :string :string]
  "The value of each variable of the service with `service-eid` named exactly one of `names`, by name."
  [service-eid :- ms/NanoIdString
   names       :- ::http-request.schema/names]
  (into {} (map (juxt :name :value)) (exactly-named :model/HttpRequestVariable service-eid names)))
