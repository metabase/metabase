(ns metabase.actions.scope
  (:require
   [metabase.actions.db :as actions.db]
   [metabase.actions.types :as types]
   [metabase.util.malli :as mu]))

;; TODO Perhaps we will prefer the FE just sending this explicitly instead?
;; For now, it is not doing this, so we infer it.
(mu/defn scope-type :- :keyword
  "Classify the scope, useful for switching on in logic and templates."
  [scope :- ::types/scope.raw]
  (condp #(contains? %2 %1) scope
    :dashcard-id  :dashcard
    :dashboard-id :dashboard
    :table-id     :table
    :unknown))

(def ^:private missing-id -1)

(defn- hydrate-from-dashcard [scope]
  (if (and (contains? scope :card-id) (contains? scope :dashboard-id))
    scope
    (let [dashboard-id (actions.db/dashcard-dashboard-id (:dashcard-id scope))]
      (merge {:dashboard-id (or dashboard-id missing-id)} scope))))

(defn- hydrate-scope* [scope]
  (cond-> scope
    (:dashcard-id scope) hydrate-from-dashcard

    (:dashboard-id scope)
    (update :collection-id #(or % (actions.db/dashboard-collection-id (:dashboard-id scope)) missing-id))

    (:table-id scope)
    (update :database-id #(or % (actions.db/table-database-id (:table-id scope)) missing-id))))

(defn- strip-nils
  "Remove any keys corresponding to nil values from the given map."
  [m]
  (into {} (filter (comp some? val) m)))

(mu/defn hydrate-scope :- ::types/scope.hydrated
  "Add the implicit keys that can be derived from the existing ones in a scope. Idempotent."
  [scope :- ::types/scope.raw]
  ;; Infer type if FE is not passing it (yet)
  (let [scope-type (or (:type scope) (scope-type scope))]
    (assoc (strip-nils
            ;; Rerun until it converges.
            (ffirst (filter (partial apply =) (partition 2 1 (iterate hydrate-scope* scope)))))
           :type scope-type)))

(mu/defn normalize-scope :- ::types/scope.normalized
  "Remove all the implicit keys that can be derived from others. Useful to form stable keys. Idempotent."
  [scope :- ::types/scope.raw]
  (cond-> (update scope :type #(or % (scope-type scope)))
    (:table-id scope)     (dissoc :database-id)
    (:dashboard-id scope) (dissoc :collection-id)
    (:dashcard-id scope)  (dissoc :dashboard-id)))
