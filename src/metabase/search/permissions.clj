(ns metabase.search.permissions
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.data-apps.core :as data-apps]
   [metabase.permissions.core :as perms]
   [metabase.search.config :as search.config :refer [SearchContext]]
   [metabase.search.hierarchy :as search.hierarchy]
   [metabase.util.malli :as mu]))

(defn sandboxed-impersonated-or-routed-user?
  "Whether sandboxing, impersonation, or routing restricts the context's data access. Missing flags count as restricted."
  [{:keys [is-impersonated-user? is-sandboxed-user? is-routed-user?]}]
  (not (and (false? is-impersonated-user?)
            (false? is-sandboxed-user?)
            (false? is-routed-user?))))

(mu/defn user-info :- [:map {:closed true}
                       [:user-id pos-int?]
                       [:is-superuser? :boolean]
                       [:is-data-analyst? :boolean]]
  "Permission inputs for the user of a search context."
  [{:keys [current-user-id is-superuser?]} :- SearchContext]
  ;; Search excludes the transforms namespace and requires query access, so the analyst role adds no SQL rights.
  ;; The post-query checks still use the current user's real role.
  {:user-id current-user-id, :is-superuser? (boolean is-superuser?), :is-data-analyst? false})

(defn- analytics-cards-clause
  "Clause dropping cards in the `analytics` namespace, or nil when `context` is one of
  [[search.config/analytics-card-contexts]]. `model-expr` is the HoneySQL expression for each row's search model."
  [context model-expr]
  (when-not (search.config/analytics-cards-allowed? context)
    [:or
     [:not-in model-expr search.config/card-models]
     [:= :collection.namespace nil]
     [:not= :collection.namespace "analytics"]]))

(mu/defn permission-level :- [:enum :read :write]
  "Permission required to return an item: write access for archived searches, read access otherwise."
  [{:keys [archived?]} :- [:map [:archived? {:optional true} [:maybe :boolean]]]]
  (if archived? :write :read))

(defn- default-namespace-clause
  "Collection predicate for the user in `search-ctx` over the rows in the default namespace and its root."
  [{:keys [context] :as search-ctx} collection-id-col model-expr]
  [:and
   (perms/visible-collections-filter-clause
    collection-id-col
    (user-info search-ctx)
    {:include-archived-items    :all
     :include-trash-collection? true
     :permission-level          (permission-level search-ctx)
     :root-namespace            nil})
   ;; This is to allow the set of namespaces indexed by the search spec for appdb-based search to also apply to
   ;; legacy search so it performs the same on MySQL
   ;; TODO(edpaget 2025-12-04): this should be a default value of the search context and then search can be restricted
   ;; to different namespaces via parameters.
   (perms/namespace-clause :collection.namespace nil true)
   (analytics-cards-clause context model-expr)])

(defn- data-actions-clause
  "Collection predicate for the user in `search-ctx` over the rows in the data actions namespace and its root."
  [search-ctx collection-id-col]
  [:and
   (perms/visible-collections-filter-clause
    collection-id-col
    (user-info search-ctx)
    {:include-archived-items    :all
     :include-trash-collection? true
     :permission-level          (permission-level search-ctx)
     :root-namespace            collection/data-actions-ns})
   [:or
    [:= collection-id-col nil]
    [:= :collection.namespace (name collection/data-actions-ns)]]])

(mu/defn permitted-collections-clause
  "Collection predicate for the user in `search-ctx`.
  The clause requires write access for archived content.
  The model expression identifies the search model of each row. An action row passes in the default namespace or in
  the data actions namespace: the two roots look the same here, so the post-query check of each action decides.
  The clause excludes analytics cards outside [[search.config/analytics-card-contexts]]."
  [search-ctx        :- SearchContext
   collection-id-col :- :keyword
   model-expr        :- [:or :keyword vector?]]
  (let [default-clause (default-namespace-clause search-ctx collection-id-col model-expr)
        action-clause  [:or default-clause (data-actions-clause search-ctx collection-id-col)]]
    (cond
      (= model-expr [:literal "action"]) action-clause
      (keyword? model-expr)              [:or
                                          [:and [:not= model-expr "action"] default-clause]
                                          [:and [:= model-expr "action"] action-clause]]
      :else                              default-clause)))

(mu/defn permitted-tables-clause
  "The WHERE clause keeping the Tables the user of `search-ctx` can query, by `table-id-col`."
  [{:keys [search-engine search-string] :as search-ctx} :- SearchContext
   table-id-col :- [:or :keyword vector?]]
  (perms/visible-tables-filter-clause
   table-id-col
   (user-info search-ctx)
   {:perms/view-data      :unrestricted
    :perms/create-queries :query-builder}
   {:active-only?                      true
    :include-published-via-collection? true
    ;; The set form has a much lower planner cost estimate, so PostgreSQL doesn't JIT-compile the query; with JIT off
    ;; the two forms take about the same time. It is used only where it was measured, keyword searches; searches
    ;; without text keep the EXISTS form until they are measured too.
    :use-grant-sets?                   (and (isa? search.hierarchy/hierarchy search-engine :search.engine/appdb)
                                            (some? search-string)
                                            (= :postgres (mdb/db-type)))}))

(mu/defn permitted-data-apps-clause
  "Build the WHERE clause that keeps the data apps the given user can read: none without the data apps feature."
  [{:keys [current-user-id is-superuser?]} :- SearchContext data-app-id-col :- [:or :keyword [:vector :keyword]]]
  (if-let [readable-ids (data-apps/visible-data-app-filter-select {:user-id       current-user-id
                                                                   :is-superuser? is-superuser?})]
    [:in data-app-id-col readable-ids]
    [:= [:inline 0] [:inline 1]]))
