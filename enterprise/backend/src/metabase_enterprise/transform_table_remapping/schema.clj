(ns metabase-enterprise.transform-table-remapping.schema
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::id
  "The ID of a TransformTableRemapping."
  ms/PositiveInt)

(mr/def ::creator
  "The user who created a TransformTableRemapping."
  [:map {:closed true}
   [:id          ::lib.schema.id/user]
   [:email       :string]
   [:first_name  [:maybe :string]]
   [:last_name   [:maybe :string]]
   [:common_name :string]])

(mr/def ::schema-name
  "The schema of a table."
  [:and ms/NonBlankString [:string {:max 254}]])

(mr/def ::table-name
  "The name of a table."
  [:and ms/NonBlankString [:string {:max 254}]])

(mr/def ::replacement-table-name
  "The name of a replacement table. It goes into the SQL of queries, so only characters that every SQL parser and
  database read in the same way are allowed: ASCII letters, digits and underscores."
  [:and ::table-name [:re #"^[A-Za-z0-9_]+$"]])

(def ^:private properties
  "The schema of each property of a TransformTableRemapping, with the key that hydration adds."
  {:id              ::id
   :database_id     ::lib.schema.id/database
   :from_schema     ::schema-name
   :from_table_name ::table-name
   :to_schema       ::schema-name
   :to_table_name   ::replacement-table-name
   :creator_id      ::models.schema/creator-id
   :created_at      ms/TemporalInstant
   :updated_at      ms/TemporalInstant
   :creator         ::creator})

(mr/def ::transform-table-remapping
  "A TransformTableRemapping: the columns of `:transform_table_remapping` except `worktree_id`, and the hydrated
  `:creator`, which is nil when the creator is not known."
  (mu/map-of
   properties
   {:required [:id :database_id :from_schema :from_table_name :to_schema :to_table_name :created_at :updated_at]
    :optional [:creator_id :creator]}))

(mr/def ::transform-table-remapping.create
  "What a caller gives to create a TransformTableRemapping. `:from_schema` can be nil, and the create function then
  throws a 400."
  (mu/map-of
   (assoc properties :from_schema [:maybe ::schema-name])
   {:required [:database_id :from_schema :from_table_name :to_schema :to_table_name]
    :optional [:creator_id]}))

(mr/def ::table-names
  "The columns of a TransformTableRemapping that name its original and replacement tables."
  (mu/map-of
   properties
   {:required [:from_schema :from_table_name :to_schema :to_table_name]}))
