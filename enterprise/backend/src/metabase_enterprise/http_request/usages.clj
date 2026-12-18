(ns metabase-enterprise.http-request.usages
  "What the HTTP actions use of the services: how many name each, and which use each name of its secrets and
  variables; and which of those names have a value."
  (:require
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(defmulti usages
  "What the HTTP actions of the worktree this thread works in, archived ones left out, use of each service, but for the
  actions with `excluded-ids`, which are about to be deleted: `{service-eid {:action-count n :secrets {name [{:id
  :name}]} :variables {name [...]}}}`, how many name the service, and those that use each name of its secrets and
  variables. The API lists from it the names that are used and that no row has, and the actions that use each stored
  row. The http-actions module, which this one can't require, implements it for `:actions`; until then nothing uses
  the services."
  {:arglists '([excluded-ids])}
  (constantly :actions))

(defmethod usages :default
  [_excluded-ids]
  {})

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
