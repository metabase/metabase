(ns metabase.query-processor.middleware.add-remaps-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.middleware.add-remaps-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.calculation :as lib.metadata.calculation]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.macros :as lib.tu.macros]
   [metabase.query-processor.middleware.add-remaps :as qp.add-remaps]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.reducible :as qp.reducible]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db))

;;; ----------------------------------------- add-fk-remaps (pre-processing) -----------------------------------------

(def ^:private remapped-field
  {:name                      "Category ID [external remap]"
   :field-id                  (meta/id :venues :category-id)
   :human-readable-field-id   (meta/id :categories :name)
   :field-name                "CATEGORY_ID"
   :human-readable-field-name "NAME"})

(def ^:private category-id-remap-metadata-provider
  (lib.tu/remap-metadata-provider
   meta/metadata-provider
   (meta/field-metadata :venues :category-id)
   (meta/field-metadata :categories :name)))

(def ^:private not-remapped
  "Expected options of a `:field` ref that remapping left alone: it is neither the original nor the new column of a
  remap."
  {::qp.add-remaps/original-field-dimension-id (symbol "nil #_\"key is not present.\"")
   ::qp.add-remaps/new-field-dimension-id      (symbol "nil #_\"key is not present.\"")})

(deftest ^:parallel remap-column-infos-test
  (testing "make sure we create the remap column tuples correctly"
    (is (=? [{:original-field-clause [:field {}
                                      (meta/id :venues :category-id)]
              :new-field-clause      [:field {:source-field (meta/id :venues :category-id)}
                                      (meta/id :categories :name)]
              :dimension             {:name                      "Category ID [external remap]"
                                      :field-id                  (meta/id :venues :category-id)
                                      :human-readable-field-id   (meta/id :categories :name)
                                      :field-name                "CATEGORY_ID"
                                      :human-readable-field-name "NAME"}}]
            (#'qp.add-remaps/remap-column-infos
             (lib/query
              category-id-remap-metadata-provider
              (meta/table-metadata :venues))
             [:stages 0])))
    (testing "but ignore remaps to `:visibility-type :sensitive` columns"
      (is (nil? (-> category-id-remap-metadata-provider
                    (lib.tu/merged-mock-metadata-provider
                     {:fields [{:id               (meta/id :categories :name)
                                :visibility-type :sensitive}]})
                    (lib/query (meta/table-metadata :venues))
                    (#'qp.add-remaps/remap-column-infos [:stages 0])))))))

(deftest ^:parallel add-fk-remaps-add-fields-test
  (testing "make sure FK remaps add an entry for the FK field to `:fields`, and returns a pair of [dimension-info updated-query]"
    (let [{:keys [remaps query]} (#'qp.add-remaps/add-fk-remaps
                                  (lib/query
                                   category-id-remap-metadata-provider
                                   (lib.tu.macros/mbql-query venues
                                     {:fields [$price $longitude $category-id]})))]
      (is (=? [remapped-field]
              remaps))
      (is (=? (lib.tu.macros/$ids venues
                {:database (meta/id)
                 :stages   [{:source-table $$venues
                             :fields       [[:field not-remapped %price]
                                            [:field not-remapped %longitude]
                                            [:field
                                             {::qp.add-remaps/original-field-dimension-id pos-int?}
                                             %category-id]
                                            [:field
                                             {:source-field                          %category-id
                                              ::qp.add-remaps/new-field-dimension-id pos-int?}
                                             %categories.name]]}]})
              query)))))

(deftest ^:parallel add-fk-remaps-do-not-add-duplicate-fields-test
  (testing "make sure we don't duplicate remappings"
    ;; make sure that we don't add duplicate columns even if the column has some weird unexpected options, i.e. we
    ;; need to do 'normalized' Field comparison for preventing duplicates.
    (doseq [category-name-options (lib.tu.macros/$ids venues
                                    [{:source-field %category-id}
                                     {:source-field               %category-id
                                      :qp/ignore-coercion true}])]
      (testing (format "\ncategories.name field options = %s" (pr-str category-name-options))
        (let [{:keys [remaps query]} (#'qp.add-remaps/add-fk-remaps
                                      (lib/query
                                       category-id-remap-metadata-provider
                                       (lib.tu.macros/mbql-query venues
                                         {:fields [$price
                                                   $category-id
                                                   [:field %categories.name category-name-options]
                                                   $longitude]})))]
          (is (=? [remapped-field]
                  remaps))
          (is (=? (lib.tu.macros/$ids venues
                    {:database (meta/id)
                     :stages   [{:source-table $$venues
                                 :fields       [[:field not-remapped %price]
                                                [:field
                                                 {::qp.add-remaps/original-field-dimension-id pos-int?}
                                                 %category-id]
                                                [:field
                                                 (assoc category-name-options ::qp.add-remaps/new-field-dimension-id pos-int?)
                                                 %categories.name]
                                                [:field not-remapped %longitude]]}]})
                  query))
          (testing "Preprocessing query again should not result in duplicate columns being added"
            (is (=? query
                    (:query (#'qp.add-remaps/add-fk-remaps query))))))))))

(deftest ^:parallel add-fk-remaps-replace-order-bys-test
  (testing "adding FK remaps should replace any existing order-bys for a field with order bys for the FK remapping Field"
    (let [{:keys [remaps query]} (#'qp.add-remaps/add-fk-remaps
                                  (lib/query
                                   category-id-remap-metadata-provider
                                   (lib.tu.macros/mbql-query venues
                                     {:fields   [$price $longitude $category-id]
                                      :order-by [[:asc $category-id]]})))]
      (is (=? [remapped-field]
              remaps))
      (is (=? (lib.tu.macros/$ids venues
                {:database (meta/id)
                 :stages   [{:source-table $$venues
                             :fields       [[:field not-remapped %price]
                                            [:field not-remapped %longitude]
                                            [:field
                                             {::qp.add-remaps/original-field-dimension-id pos-int?}
                                             %category-id]
                                            [:field
                                             {:source-field                          %category-id
                                              ::qp.add-remaps/new-field-dimension-id pos-int?}
                                             %categories.name]]
                             :order-by     [[:asc {} [:field
                                                      {:source-field                          %category-id
                                                       ::qp.add-remaps/new-field-dimension-id pos-int?}
                                                      %categories.name]]]}]})
              query)))))

(deftest ^:parallel add-fk-remaps-replace-breakouts-test
  (testing "adding FK remaps should replace any existing breakouts for a field with order bys for the FK remapping Field"
    (let [{:keys [remaps query]} (#'qp.add-remaps/add-fk-remaps
                                  (lib/query
                                   category-id-remap-metadata-provider
                                   (lib.tu.macros/mbql-query venues
                                     {:breakout    [$category-id]
                                      :aggregation [[:count]]})))]
      (is (=? [remapped-field]
              remaps))
      (is (=? (lib.tu.macros/$ids venues
                {:database (meta/id)
                 :stages   [{:source-table $$venues
                             :breakout     [[:field
                                             {:source-field                          %category-id
                                              ::qp.add-remaps/new-field-dimension-id pos-int?}
                                             %categories.name]
                                            [:field
                                             {::qp.add-remaps/original-field-dimension-id pos-int?}
                                             %category-id]]
                             :aggregation  [[:count {}]]}]})
              query)))))

(deftest ^:parallel add-fk-remaps-nested-queries-test
  (testing "make sure FK remaps work with nested queries"
    (let [{:keys [remaps query]} (#'qp.add-remaps/add-fk-remaps
                                  (lib/query
                                   category-id-remap-metadata-provider
                                   (lib.tu.macros/mbql-query venues
                                     {:source-query {:source-table $$venues
                                                     :fields       [$price $longitude $category-id]}})))]
      (is (=? [remapped-field]
              remaps))
      (is (=? (lib.tu.macros/$ids venues
                {:database (meta/id)
                 :stages   [{:source-table $$venues
                             :fields       [[:field not-remapped %price]
                                            [:field not-remapped %longitude]
                                            [:field
                                             {::qp.add-remaps/original-field-dimension-id pos-int?}
                                             %category-id]
                                            [:field
                                             {:source-field                          %category-id
                                              ::qp.add-remaps/new-field-dimension-id pos-int?}
                                             %categories.name]]}
                            {:lib/type :mbql.stage/mbql}]})
              query)))))

(deftest ^:parallel add-remapped-columns-with-previous-stage-test
  (let [query        (-> (lib/query category-id-remap-metadata-provider (meta/table-metadata :venues))
                         (lib/append-stage)
                         (lib/with-fields [(meta/field-metadata :venues :category-id)]))
        dimension-id (get-in (lib.metadata/field category-id-remap-metadata-provider (meta/id :venues :category-id))
                             [:lib/external-remap :id])]
    ;; The `lib/append-stage` models the sandbox behaviour where an extra stage is added
    ;; and the `remap-column-infos` become name based instead of id based
    (is (=? {:stages [{}
                      {:fields [[:field {::qp.add-remaps/original-field-dimension-id dimension-id}
                                 (meta/id :venues :category-id)]
                                [:field {::qp.add-remaps/new-field-dimension-id dimension-id}
                                 (meta/id :categories :name)]]}]}
            (qp.add-remaps/add-remapped-columns query)))))

;;; ---------------------------------------- remap-results (post-processing) -----------------------------------------

(defn- remap-results [query metadata rows]
  (let [query (merge (lib/query (qp.store/metadata-provider) (lib.metadata/table (qp.store/metadata-provider) (meta/id :venues)))
                     query)
        rff   (qp.add-remaps/remap-results query qp.reducible/default-rff)
        rf  (rff metadata)]
    (transduce identity rf rows)))

(defn venues-column-metadata []
  (mapv lib/lib-metadata-column->legacy-metadata-column
        (lib.metadata/bulk-metadata-or-throw
         (qp.store/metadata-provider)
         :metadata/column
         [(meta/id :venues :id)
          (meta/id :venues :name)
          (meta/id :venues :category-id)
          (meta/id :venues :price)])))

(deftest ^:parallel remap-human-readable-values-test
  (testing "remapping columns with `human_readable_values`"
    (qp.store/with-metadata-provider (lib.tu/remap-metadata-provider
                                      meta/metadata-provider
                                      (meta/field-metadata :venues :category-id)
                                      {4 "Foo", 11 "Bar", 29 "Baz", 20 "Qux", nil "Quux"})
      (is (=? {:status    :completed
               :row_count 6
               :data      {:rows [[1 "Red Medicine"                   4 3 "Foo"]
                                  [2 "Stout Burgers & Beers"         11 2 "Bar"]
                                  [3 "The Apple Pan"                 11 2 "Bar"]
                                  [4 "Wurstküche"                    29 2 "Baz"]
                                  [5 "Brite Spot Family Restaurant"  20 2 "Qux"]
                                  [6 "Spaghetti Warehouse"          nil 2 "Quux"]]
                           :cols [{:name "ID"}
                                  {:name "NAME"}
                                  {:name "CATEGORY_ID", :remapped_to "Category ID [internal remap]"}
                                  {:name "PRICE"}
                                  {:name "Category ID [internal remap]", :remapped_from "CATEGORY_ID"}]}}
              (remap-results
               {}
               {:cols (venues-column-metadata)}
               [[1 "Red Medicine"                   4 3]
                [2 "Stout Burgers & Beers"         11 2]
                [3 "The Apple Pan"                 11 2]
                [4 "Wurstküche"                    29 2]
                [5 "Brite Spot Family Restaurant"  20 2]
                [6 "Spaghetti Warehouse"          nil 2]]))))))

(deftest ^:parallel remap-human-readable-string-column-test
  (testing "remapping string columns with `human_readable_values`"
    (qp.store/with-metadata-provider (lib.tu/remap-metadata-provider
                                      meta/metadata-provider
                                      (meta/field-metadata :venues :name)
                                      {"apple"  "Appletini"
                                       "banana" "Bananasplit"
                                       "kiwi"   "Kiwi-flavored Thing"})
      (is (=? {:status    :completed
               :row_count 3
               :data      {:rows [[1 "apple"   4 3 "Appletini"]
                                  [2 "banana" 11 2 "Bananasplit"]
                                  [3 "kiwi"   11 2 "Kiwi-flavored Thing"]]
                           :cols [{:name "ID"}
                                  {:name "NAME", :remapped_to "Name [internal remap]"}
                                  {:name "CATEGORY_ID"}
                                  {:name "PRICE"}
                                  {:name "Name [internal remap]", :remapped_from "NAME"}]}}
              (remap-results
               {}
               {:cols (venues-column-metadata)}
               [[1 "apple"   4 3]
                [2 "banana" 11 2]
                [3 "kiwi"   11 2]]))))))

(deftest ^:parallel transform-values-for-col-test
  (testing "test that different columns types are transformed"
    (is (= (map list [123M 123.0 123N 123 "123"])
           (map #(#'qp.add-remaps/transform-values-for-col {:base-type %} [123] false)
                [:type/Decimal :type/Float :type/BigInteger :type/Integer :type/Text])))
    (testing "and stringified if necessary"
      (is (= (map list ["9007199254740992" "9007199254740992" "9007199254740992"])
             (map #(#'qp.add-remaps/transform-values-for-col {:base-type %} [9007199254740992] true)
                  [:type/Integer :type/BigInteger :type/Decimal]))))))

(deftest ^:parallel external-remappings-metadata-test
  (testing "test that external remappings get the appropriate `:remapped_from`/`:remapped_to` info"
    (qp.store/with-metadata-provider meta/metadata-provider
      (is (=? {:status    :completed
               :row_count 0
               :data      {:rows []
                           :cols [{:name "ID"}
                                  {:name "NAME"}
                                  {:name        "CATEGORY_ID"
                                   :remapped_to "CATEGORY"}
                                  {:name "PRICE"}
                                  {:name          "CATEGORY"
                                   :remapped_from "CATEGORY_ID"
                                   :display_name  "My Venue Category"}]}}
              (remap-results
               {::qp.add-remaps/external-remaps [{:id                        1000
                                                  :name                      "My Venue Category"
                                                  :field-id                  (meta/id :venues :category-id)
                                                  :field-name                "category_id"
                                                  :human-readable-field-id   1
                                                  :human-readable-field-name "category_name"}]}
               {:cols (let [[venues-id venues-name venues-category-id venues-price]
                            (venues-column-metadata)]
                        [venues-id
                         venues-name
                         (assoc-in venues-category-id [:options ::qp.add-remaps/original-field-dimension-id] 1000)
                         venues-price
                         (-> venues-category-id
                             (assoc :name "CATEGORY")
                             (assoc-in [:options ::qp.add-remaps/new-field-dimension-id] 1000))])}
               []))))))

(deftest ^:parallel dimension-remappings-test
  (testing "Make sure columns from remapping Dimensions are spliced into the query during pre-processing"
    (let [mp           (lib.tu/remap-metadata-provider
                        meta/metadata-provider
                        (meta/field-metadata :orders :product-id)
                        (meta/field-metadata :products :title))
          query        (lib.tu.macros/mbql-query orders
                         {:fields   [$id $user-id $product-id $subtotal $tax $total $discount !default.created-at $quantity]
                          :joins    [{:fields       :all
                                      :source-table $$products
                                      :condition    [:= $product-id &Products.products.id]
                                      :alias        "Products"}]
                          :order-by [[:asc $id]]
                          :limit    2})
          dimension-id (get-in (lib.metadata/field mp (meta/id :orders :product-id))
                               [:lib/external-remap :id])]
      (doseq [nesting-level [0 1]
              :let          [query (reduce
                                    (fn [query _]
                                      (lib/append-stage query))
                                    (lib/query mp query)
                                    (range nesting-level))]]
        (testing (format "nesting level = %d" nesting-level)
          (is (= (-> query
                     ;; the third column, PRODUCT_ID, is the original column of the remap...
                     (update-in [:stages 0 :fields 2 1] assoc ::qp.add-remaps/original-field-dimension-id dimension-id)
                     ;; ...and the remapped column is added after the others
                     (update-in [:stages 0 :fields] conj (lib.tu.macros/$ids orders
                                                           [:field
                                                            {:source-field                          %product-id
                                                             ::qp.add-remaps/new-field-dimension-id dimension-id}
                                                            %products.title]))
                     (assoc ::qp.add-remaps/external-remaps [{:id                        dimension-id
                                                              :field-id                  (meta/id :orders :product-id)
                                                              :name                      "Product ID [external remap]"
                                                              :human-readable-field-id   (meta/id :products :title)
                                                              :field-name                "PRODUCT_ID"
                                                              :human-readable-field-name "TITLE"}]))
                 (-> (#'qp.add-remaps/add-remapped-columns query)
                     ;; the added column has a random `:lib/uuid`
                     (update-in [:stages 0 :fields 9 1] dissoc :lib/uuid)))))))))

(deftest ^:parallel fk-remaps-with-multiple-columns-with-same-name-test
  (testing "Make sure we remap to the correct column when some of them have duplicate names"
    (let [query                                     (lib/query
                                                     category-id-remap-metadata-provider
                                                     (lib.tu.macros/mbql-query venues
                                                       {:fields   [$name $category-id]
                                                        :order-by [[:asc $name]]
                                                        :limit    4}))
          {remap-info :remaps, preprocessed :query} (#'qp.add-remaps/add-fk-remaps query)]
      (testing "Preprocessing"
        (testing "Remap info"
          (is (=? (lib.tu.macros/$ids venues
                    [{:id                        pos-int?
                      :field-id                  %category-id
                      :name                      "Category ID [external remap]"
                      :human-readable-field-id   %categories.name
                      :field-name                "CATEGORY_ID"
                      :human-readable-field-name "NAME"}])
                  remap-info)))
        (testing "query"
          (is (=? (lib.tu.macros/$ids venues
                    {:database (meta/id)
                     :stages   [{:source-table $$venues
                                 :fields       [[:field not-remapped %name]
                                                [:field {::qp.add-remaps/original-field-dimension-id pos-int?} %category-id]
                                                [:field {:source-field                          %category-id
                                                         ::qp.add-remaps/new-field-dimension-id pos-int?}
                                                 %categories.name]]
                                 :order-by     [[:asc {} [:field not-remapped %name]]]
                                 :limit        4}]})
                  preprocessed))))
      (testing "Post-processing"
        (let [dimension-id (get-in (lib.metadata/field category-id-remap-metadata-provider (meta/id :venues :category-id))
                                   [:lib/external-remap :id])
              _            (is (pos-int? dimension-id))
              metadata     (lib.tu.macros/$ids venues
                             {:cols [{:name         "NAME"
                                      :id           %name
                                      :base_type    :type/Text
                                      :display_name "Name"}
                                     {:name         "CATEGORY_ID"
                                      :id           %category-id
                                      :base_type    :type/Integer
                                      :display_name "Category ID"
                                      :options      {::qp.add-remaps/original-field-dimension-id dimension-id}}
                                     {:name         "NAME_2"
                                      :id           %categories.name
                                      :base_type    :type/Text
                                      :display_name "Category → Name"
                                      :fk_field_id  %category-id
                                      :options      {::qp.add-remaps/new-field-dimension-id dimension-id}}]})]
          (testing "metadata"
            (is (=? {:cols [{:name         "NAME"
                             :display_name "Name"}
                            {:name         "CATEGORY_ID"
                             :display_name "Category ID"
                             :remapped_to  "NAME_2"}
                            {:name          "NAME_2"
                             :display_name  "Category ID [external remap]"
                             :remapped_from "CATEGORY_ID"}]}
                    (#'qp.add-remaps/add-remapped-to-and-from-metadata metadata remap-info nil)))))))))

(deftest ^:parallel multiple-fk-remaps-test
  (testing "Should be able to do multiple FK remaps via different FKs from Table A to Table B (#9236)\n"
    (let [mp                                        (-> meta/metadata-provider
                                                        (lib.tu/merged-mock-metadata-provider
                                                         {:fields [{:id (meta/id :venues :id)
                                                                    :fk-target-field-id (meta/id :categories :id)}]})
                                                        (lib.tu/remap-metadata-provider (meta/id :venues :category-id)
                                                                                        (meta/id :categories :name))
                                                        (lib.tu/remap-metadata-provider (meta/id :venues :id)
                                                                                        (meta/id :categories :name)))
          query                                     (lib/query
                                                     mp
                                                     (lib.tu.macros/mbql-query venues
                                                       {:fields   [$category-id $id $name]
                                                        :order-by [[:asc $id]]
                                                        :limit    3}))
          category-id-dimension-id                  (-> (lib.metadata/field mp (meta/id :venues :category-id))
                                                        (get-in [:lib/external-remap :id]))
          id-dimension-id                           (-> (lib.metadata/field mp (meta/id :venues :id))
                                                        (get-in [:lib/external-remap :id]))
          {remap-info :remaps, preprocessed :query} (#'qp.add-remaps/add-fk-remaps query)]
      (testing "Pre-processing"
        (testing "Remap info"
          (is (=? (lib.tu.macros/$ids venues
                    [{:id                        category-id-dimension-id
                      :field-id                  %category-id
                      :name                      "Category ID [external remap]"
                      :human-readable-field-id   %categories.name
                      :field-name                "CATEGORY_ID"
                      :human-readable-field-name "NAME"}
                     {:id                        id-dimension-id
                      :field-id                  %id
                      :name                      "ID [external remap]"
                      :human-readable-field-id   %categories.name
                      :field-name                "ID"
                      :human-readable-field-name "NAME_2"}])
                  remap-info))))
      (testing "query"
        (is (=? (lib.tu.macros/$ids venues
                  {:database (meta/id)
                   :stages   [{:source-table $$venues
                               :fields       [[:field
                                               {::qp.add-remaps/original-field-dimension-id category-id-dimension-id}
                                               %category-id]
                                              [:field
                                               {::qp.add-remaps/original-field-dimension-id id-dimension-id}
                                               %id]
                                              [:field not-remapped %name]
                                              [:field
                                               {:source-field                          %category-id
                                                ::qp.add-remaps/new-field-dimension-id category-id-dimension-id}
                                               %categories.name]
                                              [:field
                                               {:source-field                          %id
                                                ::qp.add-remaps/new-field-dimension-id id-dimension-id}
                                               %categories.name]]}]})
                preprocessed)
            "should have 5 fields: CATEGORY_ID, ID, and NAME from the original query; then CATEGORY_ID->NAME and ID->NAME remaps"))
      (testing "Post-processing"
        (let [metadata (lib.tu.macros/$ids venues
                         {:cols [{:name         "CATEGORY_ID"
                                  :id           %category-id
                                  :base_type    :type/Integer
                                  :display_name "Category ID"
                                  :options      {::qp.add-remaps/original-field-dimension-id category-id-dimension-id}}
                                 {:name         "ID"
                                  :id           %id
                                  :base_type    :type/BigInteger
                                  :display_name "ID"
                                  :options      {::qp.add-remaps/original-field-dimension-id id-dimension-id}}
                                 {:name         "NAME"
                                  :id           %name
                                  :base_type    :type/Text
                                  :display_name "Name"}
                                 {:name         "NAME_2"
                                  :id           %categories.name
                                  :base_type    :type/Text
                                  :display_name "Categories → Name"
                                  :fk_field_id  %category-id
                                  :options      {::qp.add-remaps/new-field-dimension-id category-id-dimension-id}}
                                 {:name         "NAME_3"
                                  :id           %categories.name
                                  :base_type    :type/Text
                                  :display_name "Categories → Name"
                                  :fk_field_id  %id
                                  :options      {::qp.add-remaps/new-field-dimension-id id-dimension-id}}]})]
          (testing "metadata"
            (is (=? {:cols [{:display_name "Category ID", :name "CATEGORY_ID", :remapped_to "NAME_2"}
                            {:display_name "ID", :name "ID", :remapped_to "NAME_3"}
                            {:display_name "Name", :name "NAME"}
                            {:display_name "Category ID [external remap]", :name "NAME_2", :remapped_from "CATEGORY_ID"}
                            {:display_name "ID [external remap]", :name "NAME_3", :remapped_from "ID"}]}
                    (#'qp.add-remaps/add-remapped-to-and-from-metadata metadata remap-info nil)))))))))

;;; TODO -- this test was actually broken in the PR that introduced it (#20154) -- it used `partial` instead of
;;; `partial=`, which ended up asserting nothing of value. However, other tests for this
;;; issue, [[metabase.query-processor.remapping-test/remapped-columns-in-joined-source-queries-test]], and a test
;;; in `e2e/test/scenarios/joins/joins.cy.spec.js`, are still passing. So I'm not sure what to do with this test. I
;;; updated it to use Lib, but it's commented out for now.
;;;
;;; Note that it mostly passes if you
;;; update [[metabase.query-processor.middleware.add-remaps/remap-column-infos]] not to ignore `:field`
;;; clauses with a `:join-alias`, altho the implicit joins don't get added by this middleware.

#_(deftest ^:parallel add-remappings-inside-joins-test
    (testing "Remappings should work inside joins (#15578)"
      (let [mp (lib.tu/remap-metadata-provider
                meta/metadata-provider
                (meta/field-metadata :orders :product-id)
                (meta/field-metadata :products :title))]
        (is (=? (lib.tu.macros/$ids products
                  {:database (meta/id)
                   :stages   [{:source-table $$products
                               :joins        [{:stages     [{:source-table $$orders}]
                                               :alias      "Q1"
                                               :fields     [[:field {:join-alias "Q1"} %orders.id]
                                                            [:field {:join-alias "Q1"} %orders.product-id]
                                                            [:field
                                                             {:source-field %orders.product-id
                                                              :join-alias   "PRODUCTS__via__PRODUCT_ID"}
                                                             %products.title]]
                                               :conditions [[:= {}
                                                             [:field not-remapped %id]
                                                             [:field {:join-alias "Q1"} %orders.product-id]]]
                                               :strategy   :left-join}
                                              {:stages      [{:source-table $$products}]
                                               :alias       "PRODUCTS__via__PRODUCT_ID"
                                               :conditions  [[:= {}
                                                              [:field not-remapped %orders.product-id]
                                                              [:field {:join-alias "PRODUCTS__via__PRODUCT_ID"} %products.id]]]
                                               :strategy    :left-join
                                               :fk-field-id %orders.product-id}]
                               :fields       [[:field {:join-alias "Q1"} %orders.id]
                                              [:field {:join-alias "Q1"} %orders.product-id]
                                              [:field {:source-field %orders.product-id} %products.title]
                                              [:field
                                               {:source-field %orders.product-id
                                                :join-alias   "PRODUCTS__via__PRODUCT_ID"}
                                               %products.title]]
                               :limit        2}]})
                (qp.add-remaps/add-remapped-columns
                 (lib/query
                  mp
                  (lib.tu.macros/mbql-query products
                    {:joins  [{:strategy     :left-join
                               :source-query {:source-table $$orders}
                               :alias        "Q1"
                               :condition    [:= $id &Q1.orders.product-id]
                               :fields       [&Q1.orders.id
                                              &Q1.orders.product-id]}]
                     :fields [&Q1.orders.id &Q1.orders.product-id]
                     :limit  2}))))))))

(deftest ^:parallel internal-remap-e2e-test
  (qp.store/with-metadata-provider (lib.tu/remap-metadata-provider
                                    (mt/metadata-provider)
                                    (mt/id :venues :category_id)
                                    (mapv first (mt/rows (qp/process-query
                                                          (mt/mbql-query categories
                                                            {:fields [$name], :order-by [[:asc $id]]})))))
    (let [query     {:database (mt/id)
                     :type     :query
                     :query    {:source-table (mt/id :venues)
                                :limit        2}}
          exp-names ["ID" "Name"  "Category ID" "Latitude" "Longitude" "Price" "Category ID [internal remap]"]]
      (testing "with original IDs"
        (let [results (qp/process-query query)]
          (is (= exp-names
                 (mapv :display_name (get-in results [:data :cols]))))
          (is (= [[1 "Red Medicine" 4 10.0646 -165.374 3 "Asian"]
                  [2 "Stout Burgers & Beers" 11 34.0996 -118.329 2 "Burger"]]
                 (mt/rows results)))))
      (testing "with stringified large integers"
        (let [results (qp/process-query (assoc-in query [:middleware :js-int-to-string?] true))]
          (is (= exp-names
                 (mapv :display_name (get-in results [:data :cols]))))
          (is (= [[1 "Red Medicine" 4 10.0646 -165.374 3 "Asian"]
                  [2 "Stout Burgers & Beers" 11 34.0996 -118.329 2 "Burger"]]
                 (mt/rows results))))))))

(defn- venues-id-and-category-query
  "The first two Venues by ID, with their ID and CATEGORY_ID."
  [mp]
  (let [id (lib.metadata/field mp (mt/id :venues :id))]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/with-fields [id (lib.metadata/field mp (mt/id :venues :category_id))])
        (lib/order-by id :asc)
        (lib/limit 2))))

(deftest ^:parallel internal-remap-values-not-in-result-cols-test
  (testing "Result cols do not carry the column's whole FieldValues remap; the rows already hold the labels"
    (let [mp      (lib.tu/remap-metadata-provider (mt/metadata-provider)
                                                  (mt/id :venues :category_id)
                                                  {4 "Asian", 11 "Burger", 50 "HIDDEN"})
          query   (venues-id-and-category-query mp)
          results (qp/process-query query)]
      (is (= [[1 4 "Asian"] [2 11 "Burger"]]
             (mt/rows results)))
      (is (=? [{:remapped_to "Category ID [internal remap]"}]
              (filter :remapped_to (mt/cols results))))
      (is (not-any? :lib/internal-remap (mt/cols results)))
      (is (seq (get-in results [:data :results_metadata :columns])))
      (is (not-any? :lib/internal-remap (get-in results [:data :results_metadata :columns])))
      (is (not (str/includes? (pr-str results) "HIDDEN")))
      (testing "expected cols"
        (is (not-any? :lib/internal-remap (qp.preprocess/query->expected-cols query)))))))

(deftest ^:parallel source-card-internal-remap-uses-field-values-test
  (testing "A query on a saved question or model is remapped with the labels of the Field's FieldValues"
    (let [mp         (lib.tu/remap-metadata-provider (mt/metadata-provider)
                                                     (mt/id :venues :category_id)
                                                     {4 "Asian", 11 "Burger"})
          card-query (venues-id-and-category-query mp)
          cols       (qp.preprocess/query->expected-cols card-query)
          stale      {:lib/type              :metadata.column.remapping/internal
                      :id                    1
                      :name                  "Category ID [internal remap]"
                      :values                [4 11]
                      :human-readable-values ["STALE-4" "STALE-11"]}]
      (doseq [[stored-desc result-metadata] {"stored metadata without an internal remap"
                                             cols
                                             "stored metadata with a stale internal remap"
                                             (mapv #(cond-> %
                                                      (= (:name %) "CATEGORY_ID") (assoc :lib/internal-remap stale))
                                                   cols)}
              card-type                     [:question :model]]
        (testing (str card-type ", " stored-desc)
          (let [mp      (lib.tu/merged-mock-metadata-provider mp {:cards [{:id              1
                                                                           :name            "Venues"
                                                                           :type            card-type
                                                                           :database-id     (mt/id)
                                                                           :dataset-query   card-query
                                                                           :result-metadata result-metadata}]})
                results (qp/process-query (lib/query mp (lib.metadata/card mp 1)))]
            (is (= [[1 4 "Asian"] [2 11 "Burger"]]
                   (mt/rows results)))
            (is (=? [{:name "CATEGORY_ID", :remapped_to "Category ID [internal remap]"}]
                    (filter :remapped_to (mt/cols results))))
            (is (not-any? :lib/internal-remap (mt/cols results)))
            (is (not (str/includes? (pr-str results) "STALE")))))))))

(deftest ^:parallel disable-remaps-still-strips-internal-remap-test
  (testing "With remaps disabled, result cols still do not carry the column's whole FieldValues remap"
    (qp.store/with-metadata-provider (lib.tu/remap-metadata-provider
                                      meta/metadata-provider
                                      (meta/field-metadata :venues :category-id)
                                      {4 "Foo", 11 "HIDDEN"})
      (let [cols  (venues-column-metadata)
            query {:middleware {:disable-remaps? true}}]
        (is (some :lib/internal-remap cols))
        (testing "remap-results"
          (let [result (remap-results query {:cols cols} [[1 "Red Medicine" 4 3]])]
            (is (= [[1 "Red Medicine" 4 3]]
                   (get-in result [:data :rows])))
            (is (= ["ID" "NAME" "CATEGORY_ID" "PRICE"]
                   (map :name (get-in result [:data :cols]))))
            (is (not-any? :lib/internal-remap (get-in result [:data :cols])))))
        (testing "remap-cols"
          (let [query (merge (lib/query (qp.store/metadata-provider)
                                        (lib.metadata/table (qp.store/metadata-provider) (meta/id :venues)))
                             query)
                cols' (qp.add-remaps/remap-cols query cols)]
            (is (= ["ID" "NAME" "CATEGORY_ID" "PRICE"]
                   (map :name cols')))
            (is (not-any? :lib/internal-remap cols'))))))))

(deftest ^:parallel binned-internal-remap-e2e-test
  (let [mp     (lib.tu/remap-metadata-provider (mt/metadata-provider)
                                               (mt/id :venues :price)
                                               {1 "One" 2 "Two" 3 "Three" 4 "Four"})
        price  (lib.metadata/field mp (mt/id :venues :price))
        query  (fn [breakout]
                 (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                     (lib/aggregate (lib/count))
                     (lib/breakout breakout)))
        binned (query (lib/with-binning price {:strategy :bin-width :bin-width 3}))]
    (testing "binned breakout keeps its bin values and gets no remapped column"
      (doseq [[stages q] {"one stage" binned, "two stages" (lib/append-stage binned)}]
        (testing stages
          (let [results (qp/process-query q)]
            (is (= ["PRICE" "count"] (mapv :name (get-in results [:data :cols]))))
            (is (not-any? :remapped_to (get-in results [:data :cols])))
            (is (= [[0 81] [3 19]] (mt/rows results)))))))
    (testing "unbinned breakout of same column is still remapped"
      (let [results (qp/process-query (query price))]
        (is (= ["PRICE" "count" "Price [internal remap]"] (mapv :name (get-in results [:data :cols]))))
        (is (= [[1 22 "One"] [2 59 "Two"] [3 13 "Three"] [4 6 "Four"]] (mt/rows results)))))))

(deftest ^:parallel different-id-types-test
  (testing "Make sure different ID types like Integers vs BigDecimals (Oracle) are handled correctly\n"
    (doseq [{:keys [base-type cast-fn]} [{:base-type :type/Integer,    :cast-fn int}
                                         {:base-type :type/Integer,    :cast-fn long}
                                         {:base-type :type/Decimal,    :cast-fn bigdec}
                                         {:base-type :type/BigInteger, :cast-fn bigint}
                                         {:base-type :type/Text,       :cast-fn str}]]
      (qp.store/with-metadata-provider meta/metadata-provider
        (testing (format "Base type = %s; IDs in result rows are %s" base-type (class (cast-fn 1)))
          (let [info (#'qp.add-remaps/col->dim-map
                      1
                      (assoc (meta/field-metadata :venues :category-id)
                             :id                 nil
                             :base-type          base-type
                             :effective-type     base-type
                             :lib/internal-remap {:lib/type              :metadata.column.remapping/internal
                                                  :id                    1
                                                  :name                  "Category ID [internal remap]"
                                                  :values                [24]
                                                  :human-readable-values ["Fashion"]}))
                f    (#'qp.add-remaps/make-row-map-fn [info])]
            (is (= [["Some store" (cast-fn 1) nil]
                    ["Another store" (cast-fn 24) "Fashion"]]
                   (transduce (map f) conj [] [["Some store" (cast-fn 1)]
                                               ["Another store" (cast-fn 24)]])))))))))

(deftest ^:parallel remapped-breakout-test
  (testing "remapped breakouts should also update the corresponding order-by"
    (let [mp           (-> meta/metadata-provider
                           (lib.tu/remap-metadata-provider (meta/id :orders :product-id)
                                                           (meta/id :products :title)))
          query        (lib/query
                        mp
                        (mt/mbql-query orders
                          {:aggregation [[:sum [:field (meta/id :orders :total)]]]
                           :breakout    [[:field
                                          (meta/id :orders :product-id)
                                          {:base-type :type/Integer}]]
                           :order-by    [[:asc [:field
                                                (meta/id :orders :product-id)
                                                {:base-type :type/Integer}]]]
                           :limit       3}))
          dimension-id (get-in (lib.metadata/field mp (meta/id :orders :product-id))
                               [:lib/external-remap :id])]
      (is (=? {:stages [{:breakout [[:field {::qp.add-remaps/new-field-dimension-id dimension-id} (meta/id :products :title)]
                                    [:field {::qp.add-remaps/original-field-dimension-id dimension-id} (meta/id :orders :product-id)]]
                         :order-by [[:asc {} [:field {::qp.add-remaps/new-field-dimension-id pos-int?} (meta/id :products :title)]]]}]}
              (qp.add-remaps/add-remapped-columns query))))))

(deftest ^:parallel add-remaps-to-joins-e2e-test
  (testing "Should add 'duplicate' remaps for self-joins (#60444)"
    ;; see https://metaboat.slack.com/archives/C0645JP1W81/p1753208898063419 for further discussion
    (let [mp    (lib.tu/remap-metadata-provider
                 meta/metadata-provider
                 (meta/id :orders :user-id) (meta/id :people :email))
          query (lib/query
                 mp
                 (lib.tu.macros/mbql-query orders
                   {:joins [{:source-table $$orders
                             :alias        "j"
                             :condition    [:= $id &j.orders.product-id]
                             :fields       :all}]}))
          preprocessed (qp.preprocess/preprocess query)]
      (testing "last stage => :joins"
        (let [joins (:joins (lib/query-stage preprocessed -1))]
          (testing "=> 0"
            (let [first-join (first joins)]
              (testing "=> first stage"
                (let [join-stage (first (:stages first-join))]
                  (is (= 10
                         (count (:fields join-stage)))
                      "first stage of the first join should have 10 fields (9 from orders plus one from the remap)")
                  (is (=? {:source-table (meta/id :orders)
                           :joins        [{:alias "PEOPLE__via__USER_ID"}]
                           :fields       [[:field {} (meta/id :orders :id)]
                                          [:field {::qp.add-remaps/original-field-dimension-id pos-int?} (meta/id :orders :user-id)]
                                          [:field {} (meta/id :orders :product-id)]
                                          [:field {} (meta/id :orders :subtotal)]
                                          [:field {} (meta/id :orders :tax)]
                                          [:field {} (meta/id :orders :total)]
                                          [:field {} (meta/id :orders :discount)]
                                          [:field {} (meta/id :orders :created-at)]
                                          [:field {} (meta/id :orders :quantity)]
                                          ;; 1 remap for self-joined orders.user-id => people.email
                                          [:field {:source-field                          (meta/id :orders :user-id)
                                                   :join-alias                            "PEOPLE__via__USER_ID"
                                                   ::qp.add-remaps/new-field-dimension-id pos-int?}
                                           (meta/id :people :email)]]}
                          join-stage))))
              (is (= 10
                     (count (:fields first-join)))
                  "first join should have 10 fields (9 from orders plus one from the remap)")
              (is (=? {:alias        "j"
                       :fields       [[:field {:join-alias "j"} (meta/id :orders :id)]
                                      [:field {:join-alias                                 "j"
                                               ::qp.add-remaps/original-field-dimension-id pos-int?}
                                       (meta/id :orders :user-id)]
                                      [:field {:join-alias "j"} (meta/id :orders :product-id)]
                                      [:field {:join-alias "j"} (meta/id :orders :subtotal)]
                                      [:field {:join-alias "j"} (meta/id :orders :tax)]
                                      [:field {:join-alias "j"} (meta/id :orders :total)]
                                      [:field {:join-alias "j"} (meta/id :orders :discount)]
                                      [:field {:join-alias "j"} (meta/id :orders :created-at)]
                                      [:field {:join-alias "j"} (meta/id :orders :quantity)]
                                      ;; 1 remap for self-joined orders.user-id => people.email
                                      [:field {:join-alias "j"} (meta/id :people :email)]]}
                      first-join))))
          (is (=? [{:alias "j"}
                   {:alias "PEOPLE__via__USER_ID"}]
                  joins))))
      (testing "last stage"
        (let [stage (-> (lib/query-stage preprocessed -1)
                        (dissoc :joins))]
          (is (= 20
                 (count (:fields stage)))
              "Should have 20 fields")
          (is (=? {:fields [;; 9 columns from orders
                            [:field {} (meta/id :orders :id)]
                            [:field {::qp.add-remaps/original-field-dimension-id pos-int?} (meta/id :orders :user-id)]
                            [:field {} (meta/id :orders :product-id)]
                            [:field {} (meta/id :orders :subtotal)]
                            [:field {} (meta/id :orders :tax)]
                            [:field {} (meta/id :orders :total)]
                            [:field {} (meta/id :orders :discount)]
                            [:field {} (meta/id :orders :created-at)]
                            [:field {} (meta/id :orders :quantity)]
                            ;; 9 columns from self-join against orders
                            [:field {:join-alias "j"} (meta/id :orders :id)]
                            [:field {:join-alias "j", ::qp.add-remaps/original-field-dimension-id pos-int?} (meta/id :orders :user-id)]
                            [:field {:join-alias "j"} (meta/id :orders :product-id)]
                            [:field {:join-alias "j"} (meta/id :orders :subtotal)]
                            [:field {:join-alias "j"} (meta/id :orders :tax)]
                            [:field {:join-alias "j"} (meta/id :orders :total)]
                            [:field {:join-alias "j"} (meta/id :orders :discount)]
                            [:field {:join-alias "j"} (meta/id :orders :created-at)]
                            [:field {:join-alias "j"} (meta/id :orders :quantity)]
                            ;;
                            ;; The order of these columns seems to be 'flexible' (I would consider either to be
                            ;; correct), and I've seen both in two different branches of mine attempting to fix this
                            ;; bug. The order doesn't matter at all to the FE, so if this changes in the future it's ok.
                            ;; -- Cam
                            ;;
                            ;;
                            ;; 1 remap for source table orders.user-id => people.email
                            [:field {:join-alias "PEOPLE__via__USER_ID", ::qp.add-remaps/new-field-dimension-id pos-int?} (meta/id :people :email)]
                            ;; 1 remap for self-joined orders.user-id => people.email
                            [:field {:join-alias "j"} (meta/id :people :email)]]}
                  stage)))))))

(deftest ^:parallel add-remaps-to-joins-e2e-test-2
  (testing "Should add remaps to join with :source-query"
    ;; see https://metaboat.slack.com/archives/C0645JP1W81/p1753208898063419 for further discussion
    (let [mp    (lib.tu/remap-metadata-provider
                 meta/metadata-provider
                 (meta/id :orders :user-id) (meta/id :people :email))
          query (lib/query
                 mp
                 (lib.tu.macros/mbql-query orders
                   {:joins [{:source-query {:source-table $$orders
                                            :order-by     [[:asc $id]]}
                             :alias        "j"
                             :condition    [:= $id &j.orders.product-id]
                             :fields       :all}]}))]
      (is (=? {:stages [{:joins  [{:alias  "j"
                                   ;; join first stage should automatically get `:fields` which should then get remaps
                                   :stages [{:source-table (meta/id :orders)
                                             :joins        [{:alias "PEOPLE__via__USER_ID"}]
                                             :order-by     [[:asc {} [:field not-remapped (meta/id :orders :id)]]]
                                             ;; should have 10 fields -- 9 from ORDERS plus the remap of ORDERS.USER_ID => PEOPLE.EMAIL
                                             :fields       #(= (count %) 10)}]
                                   ;; should forward the 10 fields from the join stage without adding any more.
                                   :fields #(= (count %) 10)}
                                  {:alias "PEOPLE__via__USER_ID"}]
                         :fields #(= (count %) 20)}]}
              (qp.preprocess/preprocess query))))))

(deftest ^:parallel multiple-fk-remaps-test-in-joins-e2e-test
  (testing "Should be able to do multiple FK remaps via different FKs from Table A to Table B in a join"
    (let [mp    (-> meta/metadata-provider
                    (lib.tu/remap-metadata-provider (meta/id :venues :category-id)
                                                    (meta/id :categories :name))
                    (lib.tu/remap-metadata-provider (meta/id :venues :id)
                                                    (meta/id :categories :name))
                    ;; mock VENUES.ID being an FK to CATEGORIES.ID (required for implicit joins to work)
                    (lib.tu/merged-mock-metadata-provider
                     {:fields [{:id                 (meta/id :venues :id)
                                :fk-target-field-id (meta/id :categories :id)}]}))
          query (lib/query
                 mp
                 (lib.tu.macros/mbql-query venues
                   {:joins  [{:source-table $$venues
                              :alias        "J"
                              :condition    [:= "a" "a"]
                              :fields       :all}]
                    :fields [$category-id
                             $id
                             $name]}))]
      (is (=? {:stages [{:joins  [{:alias  "J"
                                   :stages [{:joins [{:alias "CATEGORIES__via__ID"}
                                                     {:alias "CATEGORIES__via__CATEGORY_ID"}]}]
                                   :fields [[:field {:join-alias "J"} (meta/id :venues :id)]
                                            [:field {:join-alias "J"} (meta/id :venues :name)]
                                            [:field {:join-alias "J"} (meta/id :venues :category-id)]
                                            [:field {:join-alias "J"} (meta/id :venues :latitude)]
                                            [:field {:join-alias "J"} (meta/id :venues :longitude)]
                                            [:field {:join-alias "J"} (meta/id :venues :price)]
                                            ;; we shouldn't use IDs here because they would be ambiguous.
                                            [:field {:join-alias "J", :source-field (meta/id :venues :id)} (meta/id :categories :name)]
                                            [:field {:join-alias "J", :source-field (meta/id :venues :category-id)} (meta/id :categories :name)]]}
                                  ;; these are in the opposite order as the join's stage because `CATEGORY_ID` appears
                                  ;; before `ID` here but the other way around above.
                                  {:alias "CATEGORIES__via__CATEGORY_ID"}
                                  {:alias "CATEGORIES__via__ID"}]
                         :fields [[:field {} (meta/id :venues :category-id)]
                                  [:field {} (meta/id :venues :id)]
                                  [:field not-remapped (meta/id :venues :name)]
                                  [:field {:join-alias "J"} (meta/id :venues :id)]
                                  [:field {:join-alias "J"} (meta/id :venues :name)]
                                  [:field {:join-alias "J"} (meta/id :venues :category-id)]
                                  [:field {:join-alias "J"} (meta/id :venues :latitude)]
                                  [:field {:join-alias "J"} (meta/id :venues :longitude)]
                                  [:field {:join-alias "J"} (meta/id :venues :price)]
                                  [:field {:join-alias "CATEGORIES__via__CATEGORY_ID"} (meta/id :categories :name)]
                                  [:field {:join-alias "CATEGORIES__via__ID"} (meta/id :categories :name)]
                                  [:field {:join-alias "J", :source-field (meta/id :venues :id)} (meta/id :categories :name)]
                                  [:field {:join-alias "J", :source-field (meta/id :venues :category-id)} (meta/id :categories :name)]]}]}
              (qp.preprocess/preprocess query))))))

(deftest ^:parallel do-not-include-remaps-in-joins-for-columns-that-are-not-in-fields-e2e-test
  (testing "Do not include remaps in joins for columns that are not in :fields (#63165)"
    (let [mp    (-> meta/metadata-provider
                    (lib.tu/remap-metadata-provider (meta/id :orders :product-id) (meta/id :products :title)))
          query (-> (lib/query mp (meta/table-metadata :people))
                    (lib/with-fields [(meta/field-metadata :people :id)])
                    (lib/join (-> (lib/join-clause (meta/table-metadata :orders))
                                  (lib/with-join-fields [(meta/field-metadata :orders :id)]))))]
      (testing `lib/returned-columns
        (binding [lib.metadata.calculation/*display-name-style* :long]
          (testing "remapping disabled"
            (is (= ["ID"
                    "Orders → ID"]
                   (map :display-name (lib/returned-columns query -1 -1)))))
          (testing "remapping enabled: should return the same columns"
            (is (= ["ID"
                    "Orders → ID"]
                   (map :display-name (lib/returned-columns query -1 -1 {:include-remaps? true})))))))
      (testing `qp.preprocess/preprocess
        (is (=? {:fields [[:field {} (meta/id :people :id)]
                          [:field {:join-alias "Orders"} (meta/id :orders :id)]]
                 :joins  [{:alias  "Orders"
                           :fields [[:field {:join-alias "Orders"} (meta/id :orders :id)]]
                           :stages [{:joins  (symbol "nil #_\"key is not present.\"")
                                     :fields [[:field {} (meta/id :orders :id)]
                                              [:field {} (meta/id :orders :user-id)]
                                              [:field {} (meta/id :orders :product-id)]
                                              [:field {} (meta/id :orders :subtotal)]
                                              [:field {} (meta/id :orders :tax)]
                                              [:field {} (meta/id :orders :total)]
                                              [:field {} (meta/id :orders :discount)]
                                              [:field {} (meta/id :orders :created-at)]
                                              [:field {} (meta/id :orders :quantity)]]}]}]}
                (-> (qp.preprocess/preprocess query) :stages first))))
      (testing `qp.preprocess/query->expected-cols
        (is (= ["ID"
                "Orders → ID"]
               (map :display_name (qp.preprocess/query->expected-cols query))))))))

(deftest ^:parallel self-join-with-remapped-columns-uses-remapping-test
  (let [mp (mt/metadata-provider)
        orders (lib.metadata/table mp (mt/id :orders))
        order-id (lib.metadata/field mp (mt/id :orders :id))
        user-id (lib.metadata/field mp (mt/id :orders :user_id))
        user-email (lib.metadata/field mp (mt/id :people :email))
        rm-mp (lib.tu/remap-metadata-provider mp user-id user-email)
        query (-> (lib/query rm-mp orders)
                  (lib/with-fields [order-id user-id])
                  (lib/join (-> (lib/join-clause orders [(lib/= order-id order-id)])
                                (lib/with-join-fields [order-id user-id])))
                  (lib/limit 3))
        result (qp/process-query query)]
    (is (= [[1 1 1 1 "borer-hudson@yahoo.com" "borer-hudson@yahoo.com"]
            [2 1 2 1 "borer-hudson@yahoo.com" "borer-hudson@yahoo.com"]
            [3 1 3 1 "borer-hudson@yahoo.com" "borer-hudson@yahoo.com"]]
           (mt/rows result)))
    (is (= [{:name "ID"}
            {:name "USER_ID", :remapped_to "EMAIL"}
            {:name "ID_2"}
            {:name "USER_ID_2", :remapped_to "EMAIL_2"}
            {:name "EMAIL", :remapped_from "USER_ID"}
            {:name "EMAIL_2", :remapped_from "USER_ID_2"}]
           (->> result
                :data
                :results_metadata
                :columns
                (mapv #(select-keys % [:name :remapped_to :remapped_from])))))))
