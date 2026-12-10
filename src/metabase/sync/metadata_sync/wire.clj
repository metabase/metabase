(ns metabase.sync.metadata-sync.wire
  "The request and response of `POST /api/warehouse/metadata/changes`, as they travel: snake_case keys, Table keys as
  `[schema-or-nil name]` arrays, and string values. The sender and the receiver both use these schemas. A response
  decoded from JSON with keyword keys is in the form the receiver applies.

  A request names what the receiver has, as blocks of hashes (`known`). An answer holds what differs, as batches,
  each with the key ranges it describes in full (`covers`) and an entry with a `hash` for each Table, and says whether
  there is more (`more`). Nothing else carries state between two requests.

  A sender and a receiver can be of different versions, so the maps are open: a receiver leaves out a key, a batch
  type or a link kind that it does not know, and a sender ignores a key of the request that it does not know. An
  optional key can also be null, except the two keys that name the receiver of a request. A receiver checks each entry
  of an answer by itself, against these schemas, and leaves out one it cannot read."
  (:require
   [metabase.sync.metadata-sync.blocks :as blocks]
   [metabase.sync.metadata-sync.links :as links]
   [metabase.sync.metadata-sync.stats :as stats]
   [metabase.sync.metadata-sync.tables :as tables]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def format-version
  "The version of the shape of what one Metabase sends another. A request names the versions its receiver reads, and a
  sender answers in one of them. A receiver refuses an answer of a version it does not read."
  2)

(def address-keys
  "The keys of a request that say whose it is: the Database, and the receiver. An answer repeats them."
  [:database :engine :receiver_database_id :receiver_instance_id])

(def database-columns
  "The Database columns that are sent. `default_schema` is not one: it depends on the login, so each instance reads
  its own."
  [:dbms_version :timezone])

(mr/def ::database
  [:map
   [:dbms_version {:optional true} [:maybe [:map {:description "the version a driver reports, in its shape"}]]]
   [:timezone     {:optional true} [:maybe :string]]])

(mu/defn database-values :- ::database
  "The values of `database`, a Database row, that are sent: each of [[database-columns]] that has one."
  [database :- [:map {:description "a Database row"}]]
  (u/remove-nils (select-keys database database-columns)))

(mu/defn database-hash :- ::blocks/hash
  "The hash of the database values `values`, as [[database-values]] gives them. A receiver computes it from its own
  Database, which holds the values of the last database batch it applied."
  [values :- ::database]
  (blocks/content-hash values))

(mr/def ::known
  "What a receiver has: its blocks of each kind, and the hash of its database values."
  [:map
   [:tables   {:optional true} [:maybe [:sequential ::blocks/block]]]
   [:links    {:optional true} [:maybe [:sequential ::blocks/block]]]
   [:stats    {:optional true} [:maybe [:sequential ::blocks/block]]]
   [:database {:optional true} [:maybe :string]]])

(mr/def ::request
  [:map {:description (str "a request for the metadata of one Database; a key that this version does not "
                           "know is ignored, so that a newer receiver is not refused")}
   [:database        ms/NonBlankString]
   [:engine          ms/NonBlankString]
   ;; these two are optional, so that the request of a version 1 receiver, which has neither, gets the refusal of its
   ;; format version; an answer must repeat both
   [:receiver_database_id {:optional true} ms/PositiveInt]
   [:receiver_instance_id {:optional true} ms/NonBlankString]
   [:format_versions [:sequential {:min 1} :int]]
   [:schema_filters  {:optional true} [:maybe ::tables/schema-filter]]
   [:known           {:optional true} [:maybe ::known]]])

(mr/def ::database-batch
  [:merge
   [:map
    [:type [:= "database"]]
    [:hash {:optional true} [:maybe :string]]]
   ::database])

(mr/def ::hashed
  [:map [:hash ::blocks/hash]])

(mr/def ::tables-batch
  [:map
   [:type   [:= "tables"]]
   [:covers [:sequential ::blocks/range]]
   [:tables [:sequential [:merge ::tables/table ::hashed]]]])

(mr/def ::links-table
  [:map
   [:schema {:optional true} [:maybe :string]]
   [:name   ms/NonBlankString]
   [:hash   ::blocks/hash]
   [:links  {:optional true} [:maybe [:sequential ::links/link]]]])

(mr/def ::links-batch
  [:map
   [:type   [:= "links"]]
   [:covers [:sequential ::blocks/range]]
   [:tables [:sequential ::links-table]]])

(mr/def ::stats-table
  [:merge
   [:map
    [:schema {:optional true} [:maybe :string]]
    [:name   ms/NonBlankString]
    [:hash   ::blocks/hash]]
   ::stats/entry])

(mr/def ::stats-batch
  [:map
   [:type   [:= "stats"]]
   [:covers [:sequential ::blocks/range]]
   [:tables [:sequential ::stats-table]]])

(mr/def ::batch
  [:multi {:dispatch :type}
   ["database"          ::database-batch]
   ["tables"            ::tables-batch]
   ["links"             ::links-batch]
   ["stats"             ::stats-batch]
   [:malli.core/default [:map {:description "a batch of a type that only a newer version knows"}
                         [:type ms/NonBlankString]]]])

(mr/def ::envelope
  "What a receiver needs of an answer before it reads its entries: the format version, the Database and the Metabase it
  is for, a type for each batch, and whether there is more. It refuses an answer without them."
  [:map
   [:format_version :int]
   [:database       ms/NonBlankString]
   [:engine         ms/NonBlankString]
   [:receiver_database_id ms/PositiveInt]
   [:receiver_instance_id ms/NonBlankString]
   [:batches        [:sequential [:map [:type ms/NonBlankString]]]]
   [:more           :boolean]])

(mr/def ::response
  "An answer. It names the Database of its request, by `database` and `engine`, and repeats the request's
  `receiver_database_id` and `receiver_instance_id`. So a receiver can refuse an answer that is for another Database
  with the same name and engine: another Database of its own, or a Database of another Metabase, also when the two
  Databases have the same id."
  [:merge
   ::envelope
   [:map
    [:batches [:sequential ::batch]]]])

(def database-not-found
  "The error code of a request for a Database the sender does not have, by name and engine. It differs from a plain
  404, which a Metabase without the endpoint returns, so that the caller can say which of the two it is."
  "metadata-sync-database-not-found")

(def database-ambiguous
  "The error code of a request for a Database name and engine that several of the sender's Databases have."
  "metadata-sync-database-ambiguous")

(def database-not-ready
  "The error code of a request for a Database whose first sync on the sender is not complete."
  "metadata-sync-database-not-ready")

(def format-version-not-read
  "The error code of a request whose receiver reads none of the format versions that the sender writes."
  "metadata-sync-format-version-not-read")
