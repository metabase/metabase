(ns metabase.queries.test-util
  "Queries and Cards for tests of sandbox questions."
  (:require
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as card]
   [metabase.test :as mt]))

(defn table-query
  "A query of every row of the test Table `table-key`."
  [table-key]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id table-key)))))

(defn venues-query
  "A query of every Venue."
  []
  (table-query :venues))

(defn price-venues-query
  "A query of the Venues of `price`."
  [price]
  (lib/filter (venues-query) (lib/= (lib.metadata/field (mt/metadata-provider) (mt/id :venues :price)) price)))

(defn price-venues-columns-query
  "A query of the `ID`, `NAME` and `PRICE` of the Venues of `price`."
  [price]
  (let [mp    (mt/metadata-provider)
        field #(lib.metadata/field mp (mt/id :venues %))]
    (-> (venues-query)
        (lib/with-fields (mapv field [:id :name :price]))
        (lib/filter (lib/= (field :price) price)))))

(defn card-query
  "A query of the Card `card-id`."
  [card-id]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/card mp card-id))))

(defn native-query
  "A native query of `sql`. `snippet-name->id`, when given, sets the id of each snippet its tags name."
  ([sql]
   (lib/native-query (mt/metadata-provider) sql))
  ([sql snippet-name->id]
   (let [query (lib/native-query (mt/metadata-provider) sql)]
     (lib/with-template-tags query (mapv (fn [tag]
                                           (cond-> tag
                                             (= :snippet (:type tag)) (assoc :snippet-id (snippet-name->id (:snippet-name tag)))))
                                         (lib/template-tags query))))))

(defn card!
  "Creates a Card of `query` as Crowberto, with the Card `columns` given, and returns its id."
  [query & {:as columns}]
  (:id (first (card/create-cards! [(merge {:name                   (mt/random-name)
                                           :display                :table
                                           :visualization_settings {}
                                           :creator_id             (mt/user->id :crowberto)
                                           :database_id            (mt/id)
                                           :dataset_query          query}
                                          columns)]))))

(defn copy-question!
  "Copies the Card `card-id`, and what it reads, as sandbox questions of no sandbox."
  [card-id]
  (queries/copy-questions! [card-id] nil))
