(ns metabase-enterprise.http-request.usages
  "Which items of other modules use the services, and the names of their secrets and variables, and the rows those
  names have."
  (:require
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(defmulti usages
  "The names of the secrets and variables of each service that `consumer`, the keyword of a module whose items call
  services, uses, each with the items that use it: `{service-eid {:secrets {name [{:id :name}]} :variables {name [...]}}}`.
  Each consumer implements it for its own keyword. The API lists from it the names that are used and that no row has,
  and the items that use each stored row."
  {:arglists '([consumer])}
  identity)

(defn- without-items
  "`consumer-usages`, what a consumer of [[usages]] answers, without its items with `ids`, and without the names that
  only they use."
  [consumer-usages ids]
  (update-vals consumer-usages
               (fn [kind->names]
                 (update-vals kind->names
                              (fn [name->items]
                                (into {}
                                      (keep (fn [[used-name items]]
                                              (when-let [left (not-empty (into [] (remove (comp ids :id)) items))]
                                                [used-name left])))
                                      name->items))))))

(defn all-usages
  "What every consumer of [[usages]] answers, merged: each name of each service with the items of every consumer that
  use it, without the items of `excluded`, `{consumer #{item-id}}`."
  ([]
   (all-usages {}))
  ([excluded]
   (transduce (map (fn [consumer]
                     (cond-> (usages consumer)
                       (excluded consumer) (without-items (excluded consumer)))))
              (partial merge-with (partial merge-with (partial merge-with into)))
              {}
              (keys (methods usages)))))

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

(def ^:private kind-models
  {:secrets   :model/HttpRequestSecret
   :variables :model/HttpRequestVariable})

(def ^:private ServiceNames
  [:map-of ms/NanoIdString [:map {:closed true}
                            [:secrets   {:optional true} ::http-request.schema/names]
                            [:variables {:optional true} ::http-request.schema/names]]])

(mu/defn set-names :- [:map-of (into [:enum] (keys kind-models)) [:set [:tuple ms/NanoIdString :string]]]
  "Of the names of each service, `{service-eid {:secrets names :variables names}}`, those of a secret or variable that
  has a value, as `[service-eid name]`, for each kind given. Runs one statement for each kind it is given names of."
  [service-names :- ServiceNames]
  (into {}
        (map (fn [kind]
               [kind (into #{}
                           (map (juxt :service_entity_id :name))
                           (http-request.db/rows-named (kind-models kind)
                                                       (vec (for [[eid kinds] service-names, n (get kinds kind)] [eid n]))
                                                       {:set? true}))]))
        (distinct (mapcat keys (vals service-names)))))
