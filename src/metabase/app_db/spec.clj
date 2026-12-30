(ns metabase.app-db.spec
  "Functions for creating JDBC DB specs for a given driver.
  Only databases that are supported as application DBs should have functions in this namespace;
  otherwise, similar functions are only needed by drivers, and belong in those namespaces."
  (:require
   [clojure.string :as str]
   [metabase.config.core :as config]))

(defmulti spec
  "Create a [[clojure.java.jdbc]] spec map from broken-out database `details`."
  {:arglists '([db-type details])}
  (fn [db-type _details]
    (keyword db-type)))

(defmethod spec :h2
  [_ {:keys [db]
      :or   {db "h2.db"}
      :as   opts}]
  (merge {:classname   "org.h2.Driver"
          :subprotocol "h2"
          :subname     db}
         (dissoc opts :db)))

(defn make-subname
  "Make a subname for the given `host`, `port`, and `db` params.  Iff `db` is not blank, then a slash will
  precede it in the subname."
  {:arglists '([host port db]), :added "0.39.0"}
  [host port db]
  (str "//" (when-not (str/blank? host) (str host ":" port)) (if-not (str/blank? db) (str "/" db) "/")))

(defn- make-aws-iam-spec [subprotocol]
  {:subprotocol (str "aws-wrapper:" subprotocol)
   :classname "software.amazon.jdbc.ds.AwsWrapperDataSource"
   :useSSL true
   :wrapperPlugins "iam"})

(defmethod spec :postgres
  [_ {:keys [host port db aws-iam]
      :or   {host "localhost", port 5432, db ""}
      :as   opts}]
  (merge
   {:classname                     "org.postgresql.Driver"
    :subprotocol                   "postgresql"
    :subname                       (make-subname host (or port 5432) db)
    ;; I think this is done to prevent conflicts with redshift driver registering itself to handle postgres://
    :OpenSourceSubProtocolOverride true
    :ApplicationName               config/mb-version-and-process-identifier}
   (when aws-iam
     (make-aws-iam-spec "postgresql"))
   (dissoc opts :host :port :db :aws-iam)))

(def ^:private mysql-url-options
  "Options that keep the MariaDB client 3.x behaving as 2.x did, in the order they are added to the URL.
  Each is a name, a value, and a pattern for the names that mean the option is already set."
  [;; 3.x only accepts a `jdbc:mysql:` URL that contains this. It has to be in the URL, not the `Properties`, and unlike
   ;; the other options it has to be in this exact case.
   ["permitMysqlScheme" "true" #"permitMysqlScheme"]
   ;; In 3.x a nil catalog in a `DatabaseMetaData` call means every database on the server. This makes it mean the
   ;; current one. Liquibase's fresh-install check would otherwise find another database's DATABASECHANGELOG, and
   ;; sync would list the tables of every database the user can read. Sync can't pass the current database's name
   ;; instead, because on a PlanetScale replica that name has a routing suffix that matches no schema (#75929).
   ["nullCatalogMeansCurrent" "true" #"(?i)null(?:Catalog|Database)MeansCurrent"]
   ;; Keep `.setReadOnly` a local hint. Otherwise each call is an extra statement, and the server rejects writes from
   ;; native queries that work today.
   ["readOnlyPropagatesToServer" "false" #"(?i)readOnlyPropagatesToServer"]])

(def ^:private mysql-app-db-url-options
  "Options for a connection to the app DB only, in the form of [[mysql-url-options]]."
  [;; Give string literals and casts the collation of the app DB's tables. The server's default, which the client uses
   ;; otherwise, can't be combined with those tables in a UNION. A warehouse's tables can have any collation, so its
   ;; connections keep the server's default.
   ["connectionCollation" "utf8mb4_unicode_ci" #"(?i)connectionCollation"]])

(defn- add-url-options [url options]
  (reduce (fn [url [option value names]]
            (if (re-find (re-pattern (str "[?&](?:" names ")(?:=|&|$)")) url)
              url
              (str url (if (str/includes? url "?") "&" "?") option "=" value)))
          url
          options))

(defn add-mysql-url-options
  "Add the options the MariaDB client 3.x needs to a MySQL JDBC URL or subname. Options that are already there win."
  [url]
  (add-url-options url mysql-url-options))

(defn add-mysql-app-db-url-options
  "Add the options that a connection to the app DB needs to a MySQL JDBC URL. Options that are already there win."
  [url]
  (-> url add-mysql-url-options (add-url-options mysql-app-db-url-options)))

(defn remove-unsupported-ssl-mode
  "Remove an `sslMode` that other clients have and the MariaDB client doesn't from `options`, a string like `a=1&b=2`."
  [options]
  ;; MySQL's own client has `PREFERRED`, and Postgres's has `prefer` and `require`. The MariaDB client 2.x ignored
  ;; `sslMode`, and 3.x refuses to connect with these values unless `useSSL` is on, when it ignores them too.
  (->> (str/split options #"&")
       (remove #(re-matches #"(?i)\s*sslMode\s*=\s*(?:preferred|prefer|require)\s*" %))
       (str/join "&")))

(defn update-mysql-url-options
  "Change the options of an app DB's `jdbc:mysql:` URL written for the MariaDB client 2.x to ones that 3.x accepts."
  [url]
  (let [[address options] (str/split url #"\?" 2)
        options           (some-> options remove-unsupported-ssl-mode not-empty)]
    (add-mysql-app-db-url-options (cond-> address
                                    options (str "?" options)))))

(defmethod spec :mysql
  [_ {:keys [host port db aws-iam ssl-cert]
      :or   {host "localhost", port 3306, db ""}
      :as   opts}]
  (merge
   {:classname   "org.mariadb.jdbc.Driver"
    :subprotocol "mysql"
    :subname     (add-mysql-url-options (make-subname host (or port 3306) db))}
   (when aws-iam
     (merge
      (make-aws-iam-spec "mysql")
      (cond
        (= ssl-cert "trust")
        {:trustServerCertificate true}

        (and ssl-cert (not= ssl-cert "trust"))
        {:sslMode       "VERIFY_CA"
         :serverSslCert ssl-cert}

        :else
        {:sslMode "VERIFY_CA"})))
   (dissoc opts :host :port :db :aws-iam :ssl-cert)))

;; !!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!
;; !!                                                                                                               !!
;; !!   Don't put database spec functions for new drivers in this namespace. These ones are only here because they  !!
;; !!  can also be used for the application DB in metabase.driver. Put functions like these for new drivers in the  !!
;; !!                                            driver namespace itself.                                           !!
;; !!                                                                                                               !!
;; !!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!
