(ns metabase-enterprise.http-request.builtin-services
  "The built-in HTTP services, which Metabase ships as the files of
  `enterprise/backend/src/metabase_enterprise/http_request/services/`, each in the format of a service file in git,
  keyed by its file name, with an entity id of its own that never changes. Every worktree holds each of them as a row,
  but one whose name a custom service of the worktree already has.

  A shipped built-in never renames or removes one of its secrets or variables, since the values an instance stores
  hang on their names: a change that would break the actions of existing instances ships as a new built-in."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.util.files :as u.files]
   [metabase.util.malli :as mu]
   [metabase.util.yaml :as yaml])
  (:import
   (java.nio.file Files Path)))

(set! *warn-on-reflection* true)

(def ^:private services-dir "metabase_enterprise/http_request/services")

(defn- read-files
  "The services of the files in [[services-dir]], each with its file name, without `.yaml`, as `:builtin`."
  []
  (u.files/with-open-path-to-resource [dir services-dir]
    (with-open [paths (Files/newDirectoryStream ^Path dir "*.yaml")]
      (->> paths
           (mapv (fn [^Path path]
                   (assoc (yaml/load path) :builtin (str/replace (str (.getFileName path)) #"\.yaml\z" ""))))
           (sort-by :builtin)
           vec))))

(def ^:private services (delay (read-files)))

(mu/defn all :- [:sequential [:merge ::http-request.schema/external-service
                              [:map [:builtin ::http-request.schema/service.builtin]]]]
  "Every built-in service, sorted by key."
  []
  @services)
