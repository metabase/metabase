(ns metabase-enterprise.http-request.models.secret
  "The HttpRequestSecret model: a named secret that HTTP requests send only to its allowed hosts. Its value is
  write-only: only [[metabase-enterprise.http-request.core/secret-values]] reads it."
  (:require
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.models.interface :as mi]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.tools.default-fields :as t2.default-fields]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/HttpRequestSecret [_model] :http_request_secret)

(doto :model/HttpRequestSecret
  (derive :metabase/model)
  (derive :hook/timestamped?)
  (derive ::mi/read-policy.superuser)
  (derive ::mi/write-policy.superuser))

(defn- normalize-origins
  "`origins` lower-cased, each once, in order."
  [origins]
  (into [] (comp (map u/lower-case-en) (distinct)) origins))

(t2/deftransforms :model/HttpRequestSecret
  {:value         (mi/transform-encrypted-text "http_request_secret.value")
   :allowed_hosts {:in  (comp mi/json-in normalize-origins)
                   :out mi/json-out-without-keywordization}})

(t2.default-fields/define-default-fields :model/HttpRequestSecret
  [:id :name :allowed_hosts :creator_id :created_at :updated_at])

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- check-names
  "Throw a 400 unless, ignoring case, no two of `rows` give the same name and no other stored HttpRequestSecret has a
  name one of them gives."
  [rows]
  (let [lower  (comp u/lower-case-en :name)
        named  (filter :name rows)
        counts (frequencies (map lower named))
        stored (group-by lower (http-request.db/secrets-named-ignoring-case (vec (keys counts))))]
    (when-let [{taken :name} (u/seek (fn [row]
                                       (or (< 1 (counts (lower row)))
                                           (some #(not= (:id %) (:id row)) (stored (lower row)))))
                                     named)]
      (throw (ex-info (tru "A secret named {0} already exists." taken) {:status-code 400 :name taken})))))

(defn- check-allowed-hosts-changes
  "Throw a 400 unless each of `updates` that changes the allowed hosts of a secret of `id->stored` gives its value too,
  so that no stored value can be sent to a new host by someone who does not know it."
  [updates id->stored]
  (when (some (fn [{:keys [id allowed_hosts] :as update}]
                (when-let [stored (id->stored id)]
                  (and allowed_hosts
                       (not (contains? update :value))
                       (not= (set (normalize-origins allowed_hosts)) (set (:allowed_hosts stored))))))
              updates)
    (throw (ex-info (tru "Changing the allowed hosts of a secret requires its value.") {:status-code 400}))))

(mu/defn create-http-request-secrets! :- [:sequential ::http-request.schema/secret]
  "Insert the HttpRequestSecret `rows` and return them, without their values, in the order of `rows`."
  [rows :- [:sequential ::http-request.schema/secret.create]]
  (app-db/create-batched! :model/HttpRequestSecret rows {:before-create check-names}))

(mu/defn update-http-request-secrets! :- :nil
  "Apply `updates`, each the `:id` of an HttpRequestSecret with the columns to change. An update that changes the
  allowed hosts of a secret gives its value too."
  [updates :- [:sequential ::http-request.schema/secret.update]]
  (app-db/update-batched! :model/HttpRequestSecret updates
                          {:before-update (fn [updates id->stored]
                                            (check-names updates)
                                            (check-allowed-hosts-changes updates id->stored))}))

(mu/defn delete-http-request-secrets! :- :nil
  "Delete the HttpRequestSecrets with `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/delete-batched! :model/HttpRequestSecret ids {}))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/HttpRequestSecret [_model]
  {:skip? false})
