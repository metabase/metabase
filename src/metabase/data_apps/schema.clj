(ns metabase.data-apps.schema
  "Malli schemas for the data-apps module."
  (:require
   [clojure.string :as str]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def max-bundle-bytes
  "Cap on a data app bundle's size (10 MiB)."
  (* 10 1024 1024))

(def ^:private reserved-slugs
  "Slugs that collide with literal `/api/ee/apps/*` sub-routes, so an app with one would be unreachable."
  #{"repo-status" "generate"})

(def ^:private reserved-export-names
  "The names a generated file cannot export: the reserved words of JavaScript, and the functions the file imports. The
  CLI keeps a copy of this list."
  #{"arguments" "await" "break" "case" "catch" "class" "const" "continue" "debugger" "default" "defineAction"
    "defineQuery" "delete" "do" "else" "enum" "eval" "export" "extends" "false" "finally" "for" "function" "if"
    "implements" "import" "in" "instanceof" "interface" "let" "new" "null" "package" "private" "protected" "public"
    "return" "static" "super" "switch" "this" "throw" "true" "try" "typeof" "var" "void" "while" "with" "yield"})

(defn- trim [x]
  (cond-> x (string? x) str/trim))

(defn- one-line [x]
  (cond-> x (string? x) (-> (str/replace #"\s+" " ") str/trim not-empty)))

(defn- relative-path [x]
  (cond-> x (string? x) (-> str/trim (str/replace #"^\./" ""))))

(defn- origin [x]
  (cond-> x (string? x) (-> str/trim u/lower-case-en (str/replace #"/+$" ""))))

(defn- distinct-vec [x]
  (cond-> x (nil? x) vec, (sequential? x) (-> distinct vec)))

(mr/def ::slug
  "A data app's slug: lowercase letters and numbers separated by single dashes, at most 100 characters."
  [:and
   {:error/message "must be lowercase letters, numbers, and dashes"}
   [:string {:max 100}]
   [:re #"^[a-z0-9]+(?:-[a-z0-9]+)*(?![\s\S])"]
   [:fn {:error/message "must not be a reserved slug"} (complement reserved-slugs)]])

(mr/def ::export-name
  "A name that a generated TypeScript file can export."
  [:and
   [:re {:error/message "must be a JavaScript identifier"} #"\A[A-Za-z_$][A-Za-z0-9_$]*\z"]
   [:fn {:error/message "must not be a reserved name"} (complement reserved-export-names)]])

(mr/def ::name
  "A data app's name, which people see."
  [:and {:decode/normalize trim} ms/NonBlankString])

(mr/def ::description
  "A data app's optional one-line summary, nil when blank."
  [:maybe {:decode/normalize one-line} [:string {:max 255}]])

(mr/def ::version
  "The data app contract version an app was built for."
  [:int {:min 1}])

(mr/def ::bundle-path
  "The path of a data app's bundle, relative to the app's directory and inside it."
  [:and
   {:decode/normalize relative-path}
   ms/NonBlankString
   [:fn {:error/message "must be relative to the app's directory and stay inside it"}
    serialization/resource-path?]
   [:fn {:error/message "must not be the app's data_app.yaml"}
    #(not= ["data_app.yaml"] (serialization/resource-path-segments %))]])

(mr/def ::allowed-host
  "An origin a data app's sandboxed bundle may fetch: scheme, host with an optional `*.` subdomain wildcard, and an
   optional port."
  [:re
   {:error/message    "must be an origin like https://api.example.com or https://*.example.com"
    :decode/normalize origin}
   #"^https?://(\*\.)?[a-z0-9-]+(\.[a-z0-9-]+)*(:\d+)?(?![\s\S])"])

(mr/def ::allowed-hosts
  "The origins a data app's sandboxed bundle may fetch, `[]` when nil."
  [:sequential {:decode/normalize {:leave distinct-vec}} ::allowed-host])

(mr/def ::bundle
  "A data app's bundle bytes."
  [:and
   bytes?
   [:fn {:error/message "must be less than 10 MiB"} #(<= (alength ^bytes %) max-bundle-bytes)]])

(def ^:private data-app-properties
  "The schema of each property of a DataApp, with the keys that hydration and serialization add."
  {:id                     ms/PositiveInt
   :entity_id              ms/NanoIdString
   :slug                   ::slug
   :name                   ::name
   :allowed_hosts          [:schema {:default []} ::allowed-hosts]
   :bundle_path            ::bundle-path
   :bundle                 ::bundle
   :bundle_hash            :string
   :enabled                :boolean
   :created_at             ms/TemporalInstant
   :updated_at             ms/TemporalInstant
   :description            ::description
   :version                [:schema {:default 1} ::version]
   :resource_collection_id ms/PositiveInt
   :serdes/meta            ::models.schema/external-meta
   :collection             ::lib.schema.id/collection
   :path                   ::bundle-path
   :serdes/resources       [:map-of :string [:maybe :string]]
   :actions                [:sequential {:default []} [:ref ::external-data-app-action]]})

(mr/def ::data-app
  "A DataApp as selected from the app DB: every column of `:data_app`."
  (mu/map-of
   data-app-properties
   {:required         [:id]
    :optional         [:entity_id :bundle :bundle_hash :enabled :created_at :updated_at :resource_collection_id]
    :optional-not-nil [:slug :name :allowed_hosts :bundle_path :description :version]}))

(mr/def ::data-app-preview
  "A data app's dev preview: the slug its manifest declares, whether or not the app exists on the instance."
  [:map {:closed true}
   [:slug :string]])

(mr/def ::data-app-info
  "What a data app's request is checked as: the app it names, or a dev preview of one, which has no ID."
  [:multi {:dispatch #(if (contains? % :id) :app :preview)}
   [:app     ::data-app]
   [:preview ::data-app-preview]])

(def ^:private unnormalized-properties
  "The [[data-app-properties]] as a caller gives them, before the hooks of the model normalize them."
  (assoc data-app-properties
         :slug          :string
         :name          :string
         :allowed_hosts [:sequential :string]
         :bundle_path   :string
         :bundle        [:or bytes? :string]
         :description   :string
         :version       :int))

(mr/def ::data-app.update
  "What an update of a data app takes: its `:id` and the columns to change, each optional."
  (mu/map-of
   unnormalized-properties
   {:required         [:id]
    :optional         [:entity_id :allowed_hosts :bundle :enabled :created_at :updated_at :description :version
                       :resource_collection_id]
    :optional-not-nil [:slug :name :bundle_path]}))

(mr/def ::data-app.create
  "What creating a data app takes: its slug, name and bundle path, and the other columns, each optional."
  (mu/map-of
   unnormalized-properties
   {:required [:slug :name :bundle_path]
    :optional [:entity_id :allowed_hosts :bundle :enabled :created_at :updated_at :description :version
               :resource_collection_id]}))

(mr/def ::external-data-app
  "A DataApp as serialization writes it, with portable references in place of ids, its bundle path under the key of its
  manifest, its bundle as a resource file, and the actions it opts in to."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    data-app-properties
    {:required         [:entity_id :slug :name :path :version :allowed_hosts :actions]
     :optional         [:serdes/meta :collection]
     :optional-not-nil [:description :serdes/resources]})])

(def ^:private data-app-action-properties
  "The schema of each property of a DataAppAction, with the keys that serialization adds."
  {:id          ms/PositiveInt
   :data_app_id ms/PositiveInt
   :action_id   ::lib.schema.id/action
   :position    ms/IntGreaterThanOrEqualToZero
   :serdes/meta ::models.schema/external-meta})

(mr/def ::data-app-action
  "A DataAppAction as selected from the app DB: an action of the data actions namespace that a data app may run."
  (mu/map-of
   data-app-action-properties
   {:required [:id]
    :optional [:data_app_id :action_id :position]}))

(mr/def ::data-app-action.create
  "What creating a DataAppAction takes: its DataApp, its Action and its position."
  (mu/map-of
   data-app-action-properties
   {:required [:data_app_id :action_id :position]}))

(mr/def ::data-app-action.update
  "What an update of a DataAppAction takes: its `:id` and its new position."
  (mu/map-of
   data-app-action-properties
   {:required [:id]
    :optional [:position]}))

(mr/def ::external-data-app-action
  "A DataAppAction as serialization writes it in its data app, with a portable reference in place of the id."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    data-app-action-properties
    {:required [:action_id :position]
     :optional [:serdes/meta]})])
