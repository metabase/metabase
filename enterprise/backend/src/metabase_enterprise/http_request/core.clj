(ns metabase-enterprise.http-request.core
  (:require
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.identity]
   [metabase-enterprise.http-request.mask]
   [metabase-enterprise.http-request.problems]
   [metabase-enterprise.http-request.render]
   [metabase-enterprise.http-request.response :refer [map-response]]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase-enterprise.http-request.send :refer [check-secret-origins]]
   [metabase-enterprise.http-request.service]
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
  setup-reasons])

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

(defmulti usages
  "The names of the secrets and env values of each service that `consumer`, the keyword of a module whose items call
  services, uses, each with the items that use it: `{service-eid {:secrets {name [{:id :name}]} :env {name [...]}}}`.
  Each consumer implements it for its own keyword. The API lists from it the names that are used and that no row has,
  and the items that use each stored row."
  {:arglists '([consumer])}
  identity)

(defn all-usages
  "What every consumer of [[usages]] answers, merged: each name of each service with the items of every consumer that
  use it."
  []
  (transduce (map usages)
             (partial merge-with (partial merge-with (partial merge-with into)))
             {}
             (keys (methods usages))))

(defmulti service-usages
  "The items of `consumer`, the keyword of a module whose items call services, that name one of the services with
  `entity-ids`, archived ones included, by entity id: `{entity-id [{:id :name}]}`."
  {:arglists '([consumer entity-ids])}
  (fn [consumer _entity-ids] consumer))

(defn all-service-usages
  "What every consumer of [[service-usages]] answers for `entity-ids`, merged."
  [entity-ids]
  (transduce (map #(service-usages % entity-ids))
             (partial merge-with into)
             {}
             (keys (methods service-usages))))

(mu/defn services-by-entity-id :- [:map-of ms/NanoIdString ::http-request.schema/service]
  "The services of the worktree this thread works in whose entity id is one of `entity-ids`, by entity id, read in one
  statement."
  [entity-ids :- [:or [:set ms/NanoIdString] [:sequential ms/NanoIdString]]]
  (into {} (map (juxt :entity_id identity)) (http-request.db/services-with-entity-ids (vec (set entity-ids)))))

(def ^:private Names
  [:or [:set :string] [:sequential :string]])

(defn- exactly-named
  "The rows of `model` of the service with `service-eid` named exactly one of `names`, as the app DB may compare names
  ignoring case (MySQL does), with their values when `values?`. No statement runs for no names."
  [model service-eid names values?]
  (let [names (set names)]
    (when (seq names)
      (filter #(names (:name %)) (http-request.db/service-rows-named model [service-eid] (vec names) values?)))))

(mu/defn secret-values :- [:map-of :string [:map {:closed true}
                                            [:value         :string]
                                            [:allowed_hosts [:sequential :string]]]]
  "The value and allowed hosts of each secret of the service with `service-eid` named exactly one of `names`, by name.
  Only the sender of HTTP requests reads them."
  [service-eid :- ms/NanoIdString
   names       :- Names]
  (into {}
        (map (fn [{secret-name :name :keys [value allowed_hosts]}]
               [secret-name {:value value :allowed_hosts allowed_hosts}]))
        (exactly-named :model/HttpRequestSecret service-eid names true)))

(mu/defn env-values :- [:map-of :string :string]
  "The value of each env value of the service with `service-eid` named exactly one of `names`, by name."
  [service-eid :- ms/NanoIdString
   names       :- Names]
  (into {} (map (juxt :name :value)) (exactly-named :model/HttpRequestEnv service-eid names true)))

(def ^:private kind-models
  {:secrets :model/HttpRequestSecret
   :env     :model/HttpRequestEnv})

(def ^:private ServiceNames
  [:map-of ms/NanoIdString [:map {:closed true}
                            [:secrets {:optional true} Names]
                            [:env     {:optional true} Names]]])

(mu/defn ids-by-name :- [:map-of (into [:enum] (keys kind-models)) [:map-of [:tuple ms/NanoIdString :string]
                                                                    ms/PositiveInt]]
  "The id of each secret and env value named exactly one of the names of its service, `{service-eid {:secrets names
  :env names}}`, by `[service-eid name]`, for each kind given. Runs one statement for each kind it is given names of."
  [service-names :- ServiceNames]
  (into {}
        (map (fn [kind]
               (let [wanted (set (for [[eid kinds] service-names, n (get kinds kind)] [eid n]))]
                 [kind (if (empty? wanted)
                         {}
                         (into {}
                               (keep (fn [{:keys [id service_entity_id] row-name :name}]
                                       (when (wanted [service_entity_id row-name])
                                         [[service_entity_id row-name] id])))
                               (http-request.db/service-rows-named (kind-models kind)
                                                                   (vec (distinct (map first wanted)))
                                                                   (vec (distinct (map second wanted)))
                                                                   false)))])))
        (distinct (mapcat keys (vals service-names)))))
