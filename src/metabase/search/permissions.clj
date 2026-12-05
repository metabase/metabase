(ns metabase.search.permissions
  (:require
   [clojure.string :as str]
   [metabase.app-db.core :as mdb]
   [metabase.data-apps.core :as data-apps]
   [metabase.permissions.core :as perms]
   [metabase.search.config :as search.config :refer [SearchContext]]
   [metabase.util.malli :as mu]))

(defn sandboxed-impersonated-or-routed-user?
  "Is the current user's view of warehouse data narrowed by a lens -- sandboxing, connection impersonation, or database
  routing? Content captured under the unrestricted lens (e.g. indexed entity values) must not be shown to such a user.
  The three flags are computed once, when the search context is built, see [[metabase.search.impl/search-context]].
  Fails closed: a flag the caller left unset (nil) counts as restricted rather than unrestricted, so we don't depend
  on the `SearchContext` schema being enforced."
  [{:keys [is-impersonated-user? is-sandboxed-user? is-routed-user?] :as _search-ctx}]
  (not (and (false? is-impersonated-user?)
            (false? is-sandboxed-user?)
            (false? is-routed-user?))))

(defn- analytics-cards-clause
  "Clause dropping cards in the `analytics` namespace, or nil when `context` is one of
  [[search.config/analytics-card-contexts]]. `model-expr` is the HoneySQL expression for each row's search model."
  [context model-expr]
  (when-not (search.config/analytics-cards-allowed? context)
    [:or
     [:not-in model-expr search.config/card-models]
     [:= :collection.namespace nil]
     [:not= :collection.namespace "analytics"]]))

(mu/defn permitted-collections-clause
  "Build the WHERE clause corresponding to which collections the given user has access to.
  `model-expr` is the HoneySQL expression for each row's search model; outside broad search, it drops the audit app's
  analytics cards (see [[search.config/analytics-card-contexts]])."
  [{:keys [archived context current-user-id is-superuser? is-data-analyst?]} :- SearchContext
   collection-id-col :- :keyword
   model-expr        :- [:or :keyword vector?]]
  [:and
   (perms/visible-collections-filter-clause collection-id-col {:user-id          current-user-id
                                                               :is-superuser?    (boolean is-superuser?)
                                                               :is-data-analyst? (boolean is-data-analyst?)} {:include-archived-items    :all
                                                                                                              :include-trash-collection? true
                                                                                                              :permission-level          (if archived :write :read)
                                                                                                              :root-namespace            nil})
   ;; This is to allow the set of namespaces indexed by the search spec for appdb-based search to also apply to
   ;; legacy search so it performs the same on MySQL
   ;; TODO(edpaget 2025-12-04): this should be a default value of the search context and then search can be restricted
   ;; to different namespaces via parameters.
   (perms/namespace-clause :collection.namespace nil true)
   (analytics-cards-clause context model-expr)])

(mu/defn permitted-tables-clause
  "The WHERE clause keeping the Tables the user of `search-ctx` can query, by `table-id-col`."
  [{:keys [current-user-id is-superuser? is-data-analyst? search-engine search-string]} :- SearchContext
   table-id-col :- [:or :keyword vector?]]
  (perms/visible-tables-filter-clause
   table-id-col
   {:user-id          current-user-id
    :is-superuser?    is-superuser?
    :is-data-analyst? is-data-analyst?}
   {:perms/view-data      :unrestricted
    :perms/create-queries :query-builder}
   ;; PostgreSQL can otherwise plan a scan of every Table and JIT-compile its permission checks
   ;; even when the keyword matches only a few index rows.
   {:active-only?                      true
    :include-published-via-collection? true
    :correlate-table-id?               (and (contains? #{:search.engine/appdb :search.engine/fulltext} search-engine)
                                            (not (str/blank? search-string))
                                            (= :postgres (mdb/db-type)))}))

(mu/defn permitted-data-apps-clause
  "Build the WHERE clause that keeps the data apps the given user can read: none without the data apps feature."
  [{:keys [current-user-id is-superuser?]} :- SearchContext data-app-id-col :- [:or :keyword [:vector :keyword]]]
  (if-let [readable-ids (data-apps/visible-data-app-filter-select {:user-id       current-user-id
                                                                   :is-superuser? is-superuser?})]
    [:in data-app-id-col readable-ids]
    [:= [:inline 0] [:inline 1]]))
