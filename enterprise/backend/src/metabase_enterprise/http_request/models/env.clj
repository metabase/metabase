(ns metabase-enterprise.http-request.models.env
  "The HttpRequestEnv model: a named value that HTTP requests can use anywhere, such as the base URL of a service.
  Unlike a secret it is readable and bound to no host."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.models.interface :as mi]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/HttpRequestEnv [_model] :http_request_env)

(doto :model/HttpRequestEnv
  (derive :metabase/model)
  (derive :hook/timestamped?)
  (derive ::mi/read-policy.superuser)
  (derive ::mi/write-policy.superuser))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- check-names
  "Throw a 400 unless, ignoring case, no two of `rows` give the same name and no other stored HttpRequestEnv has a name
  one of them gives."
  [rows]
  (let [lower  (comp u/lower-case-en :name)
        named  (filter :name rows)
        counts (frequencies (map lower named))
        stored (group-by lower (http-request.db/envs-named-ignoring-case (vec (keys counts))))]
    (when-let [{taken :name} (u/seek (fn [row]
                                       (or (< 1 (counts (lower row)))
                                           (some #(not= (:id %) (:id row)) (stored (lower row)))))
                                     named)]
      (throw (ex-info (tru "An env value named {0} already exists." taken) {:status-code 400 :name taken})))))

(mu/defn create-http-request-envs! :- [:sequential ::http-request.schema/env]
  "Insert the HttpRequestEnv `rows` and return them in the order of `rows`."
  [rows :- [:sequential ::http-request.schema/env.create]]
  (app-db/create-batched! :model/HttpRequestEnv rows {:before-create check-names}))

(mu/defn update-http-request-envs! :- :nil
  "Apply `updates`, each the `:id` of an HttpRequestEnv with the columns to change."
  [updates :- [:sequential ::http-request.schema/env.update]]
  (app-db/update-batched! :model/HttpRequestEnv updates {:before-update (fn [updates _id->stored]
                                                                          (check-names updates))}))

(mu/defn delete-http-request-envs! :- :nil
  "Delete the HttpRequestEnvs with `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/delete-batched! :model/HttpRequestEnv ids {}))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/HttpRequestEnv [_model]
  {:skip? false})
