(ns metabase.lib-metric.dimension.curated-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib-metric.dimension.curated :as curated]))

(def ^:private id-1 "11111111-1111-4111-8111-111111111111")
(def ^:private id-2 "22222222-2222-4222-8222-222222222222")
(def ^:private id-3 "33333333-3333-4333-8333-333333333333")
(def ^:private id-4 "44444444-4444-4444-8444-444444444444")

(defn- target
  "A mapping target: a reference to the Field `field-id`, or to a column by name, with `opts`."
  [opts field-id]
  [:field (assoc opts :lib/uuid (str (random-uuid))) field-id])

(defn- pair
  "A computed pair for a column with `column-key` and Field `field-id`, as
  [[metabase.lib-metric.dimension.jvm/compute-dimension-pairs]] returns it. `target-opts` are the options of its
  mapping target."
  ([column-key field-id]
   (pair column-key field-id {}))
  ([column-key field-id target-opts]
   {:dimension  {:id             "99999999-9999-4999-8999-999999999999"
                 :name           (:column column-key)
                 :display-name   (str "Column " (:column column-key))
                 :effective-type :type/Text
                 :sources        [{:type :field, :field-id field-id}]}
    :mapping    {:type     :table
                 :table-id 7
                 :target   (target target-opts field-id)}
    :column-key column-key}))

(def ^:private own-pair    (pair {:column "CATEGORY"} 10))
(def ^:private joined-pair (pair {:column "EAN", :join-alias "P"} 20 {:join-alias "P"}))
(def ^:private fk-pair     (pair {:column "EMAIL", :fk "USER_ID"} 30 {:source-field 31}))

(deftest ^:parallel pair->curated-dimension-test
  (testing "the entry for a pair names the pair's column and holds nothing a user sets"
    (is (= {:id "99999999-9999-4999-8999-999999999999", :name "EMAIL", :column "EMAIL", :fk "USER_ID"}
           (curated/pair->curated-dimension fk-pair)))))

(deftest ^:parallel resolve-curated-dimensions-test
  (let [curated-dimensions [{:id id-1, :name "customer__email", :column "EMAIL", :fk "USER_ID"
                             :display-name "Customer email", :description "Where we write to", :default true}
                            {:id id-2, :name "EAN", :column "EAN", :join-alias "P"}
                            {:id id-3, :name "CREATED_AT", :column "CREATED_AT", :default-temporal-unit :month}]
        {:keys [dimensions dimension-mappings]}
        (curated/resolve-curated-dimensions curated-dimensions [own-pair joined-pair fk-pair])]
    (testing "one dimension for each entry, in the order of the entries and with their ids"
      (is (= [id-1 id-2 id-3]
             (mapv :id dimensions))))
    (testing "an entry whose column key matches a pair is active, with the column's properties under what it holds"
      (is (= {:id             id-1
              :name           "customer__email"
              :display-name   "Customer email"
              :description    "Where we write to"
              :default        true
              :effective-type :type/Text
              :sources        [{:type :field, :field-id 30}]
              :status         :status/active}
             (first dimensions)))
      (testing "and keeps the column's own display name when it sets none"
        (is (= "Column EAN"
               (:display-name (second dimensions))))))
    (testing "each active dimension has the mapping of its pair, under its own id"
      (is (= [{:dimension-id id-1, :table-id 7, :field-id 30, :source-field 31}
              {:dimension-id id-2, :table-id 7, :field-id 20, :source-field nil}]
             (mapv (fn [{:keys [dimension-id table-id], [_tag opts field-id] :target}]
                     {:dimension-id dimension-id
                      :table-id     table-id
                      :field-id     field-id
                      :source-field (:source-field opts)})
                   dimension-mappings))))
    (testing "an entry whose column key matches no pair is orphaned: it has what it holds, and no mapping"
      (is (=? {:id                    id-3
               :name                  "CREATED_AT"
               :default-temporal-unit :month
               :status                :status/orphaned
               :status-message        "Column 'CREATED_AT' cannot be found in the data source"
               :effective-type        (symbol "nil #_\"key is not present.\"")
               :sources               (symbol "nil #_\"key is not present.\"")}
              (last dimensions))))))

(deftest ^:parallel resolve-curated-dimensions-needs-the-whole-column-key-test
  (testing "an entry matches a pair only on its whole column key"
    (let [status (fn [curated-dimension]
                   (-> (curated/resolve-curated-dimensions [(merge {:id id-1, :name "x"} curated-dimension)]
                                                           [own-pair joined-pair fk-pair])
                       :dimensions first :status))]
      (is (= :status/active (status {:column "EMAIL", :fk "USER_ID"})))
      (testing "not when it leaves the foreign key out"
        (is (= :status/orphaned (status {:column "EMAIL"}))))
      (testing "not when it names another foreign key"
        (is (= :status/orphaned (status {:column "EMAIL", :fk "OWNER_ID"}))))
      (testing "not when it names a join that the column is not in"
        (is (= :status/orphaned (status {:column "CATEGORY", :join-alias "P"})))))))

(def ^:private curated-list
  [{:id id-1, :name "CATEGORY", :column "CATEGORY", :default true}
   {:id id-2, :name "EAN", :column "EAN", :join-alias "P", :description "Barcode"}
   {:id id-3, :name "EMAIL", :column "EMAIL", :fk "USER_ID", :default-temporal-unit :month}])

(deftest ^:parallel add-curated-dimensions-test
  (let [addition {:id id-4, :name "TITLE", :column "TITLE"}]
    (testing "additions go at the end"
      (is (= (conj curated-list addition)
             (curated/add-curated-dimensions curated-list [addition]))))
    (testing "an addition whose id the list already has is left out"
      (is (= curated-list
             (curated/add-curated-dimensions curated-list [(assoc addition :id id-2)]))))))

(deftest ^:parallel remove-curated-dimensions-test
  (is (= [(second curated-list)]
         (curated/remove-curated-dimensions curated-list [id-1 id-3 id-4]))))

(deftest ^:parallel reorder-curated-dimensions-test
  (testing "the listed entries come first, in the given order, and the others follow in their own order"
    (is (= [id-3 id-1 id-2]
           (mapv :id (curated/reorder-curated-dimensions curated-list [id-3]))))
    (is (= [id-2 id-3 id-1]
           (mapv :id (curated/reorder-curated-dimensions curated-list [id-2 id-4 id-3]))))))

(deftest ^:parallel update-curated-dimension-test
  (testing "only the entry with the id changes"
    (is (= [(first curated-list) (assoc (second curated-list) :display-name "Barcode number") (last curated-list)]
           (curated/update-curated-dimension curated-list id-2 {:display-name "Barcode number"}))))
  (testing "a description or a default temporal unit is set, and removed with nil"
    (is (= {:id id-2, :name "EAN", :column "EAN", :join-alias "P", :default-temporal-unit :year}
           (second (curated/update-curated-dimension curated-list id-2 {:description           nil
                                                                        :default-temporal-unit :year}))))
    (is (= {:id id-3, :name "EMAIL", :column "EMAIL", :fk "USER_ID", :description "Contact"}
           (last (curated/update-curated-dimension curated-list id-3 {:description           "Contact"
                                                                      :default-temporal-unit nil})))))
  (testing "a key that the updates leave out stays"
    (is (= curated-list
           (curated/update-curated-dimension curated-list id-2 {}))))
  (testing "with a pair, the entry names the pair's column and takes its name, and keeps the rest"
    (is (= {:id id-3, :name "EAN", :column "EAN", :join-alias "P", :default-temporal-unit :month}
           (last (curated/update-curated-dimension curated-list id-3 {:pair joined-pair}))))
    (testing "without a key of its earlier column key that the new one lacks"
      (is (= {:id id-2, :name "CATEGORY", :column "CATEGORY", :description "Barcode"}
             (second (curated/update-curated-dimension curated-list id-2 {:pair own-pair})))))))

(deftest ^:parallel set-default-curated-dimension-test
  (testing "the entry with the id becomes the only default dimension"
    (is (= [id-3]
           (into [] (comp (filter :default) (map :id))
                 (curated/set-default-curated-dimension curated-list id-3)))))
  (testing "nil leaves no default dimension, and no `:default` key"
    (is (= (update curated-list 0 dissoc :default)
           (curated/set-default-curated-dimension curated-list nil)))))

(defn- stored-dimension
  "A dimension of a list stored in the earlier format: `dimension` with a copy of column properties and a status."
  [dimension]
  (merge {:effective-type :type/Text
          :sources        [{:type :field, :field-id 1}]
          :group          {:id "g", :type "main", :display-name "Orders"}
          :status         :status/active}
         dimension))

(deftest ^:parallel stored-dimensions->curated-dimensions-test
  (let [dimensions [(stored-dimension {:id id-1, :name "EMAIL", :display-name "Customer email", :default true})
                    (stored-dimension {:id id-2, :name "EAN", :description "Barcode", :default-temporal-unit :month})
                    (stored-dimension {:id id-3, :name "CATEGORY", :status :status/orphaned})]
        mappings   [{:type :table, :dimension-id id-3, :target (target {} 10)}
                    {:type :table, :dimension-id id-1, :target (target {:source-field 31} 30)}
                    {:type :table, :dimension-id id-2, :target (target {:join-alias "P"} 20)}]]
    (testing "the same dimensions, in the same order and with the same ids, each with the column key of its target"
      (is (= [{:id id-1, :name "EMAIL", :column "EMAIL", :fk "USER_ID", :display-name "Customer email", :default true}
              {:id id-2, :name "EAN", :column "EAN", :join-alias "P", :description "Barcode"
               :default-temporal-unit :month}
              {:id id-3, :name "CATEGORY", :column "CATEGORY"}]
             (curated/stored-dimensions->curated-dimensions dimensions mappings [own-pair joined-pair fk-pair] {}))))))

(deftest ^:parallel stored-dimensions->curated-dimensions-same-target-test
  (testing "of two pairs with the same target, the one with the name of the dimension gives the column key"
    ;; Two columns of a Card that are the same Field, such as those of a table joined to itself, get one target.
    (let [price   (assoc-in (pair {:column "PRICE"} 40) [:dimension :name] "PRICE")
          price-2 (assoc-in (pair {:column "P2__PRICE"} 40) [:dimension :name] "PRICE_2")
          convert (fn [dimension-name]
                    (curated/stored-dimensions->curated-dimensions
                     [(stored-dimension {:id id-1, :name dimension-name})]
                     [{:type :table, :dimension-id id-1, :target (target {} 40)}]
                     [price price-2]
                     {}))]
      (is (= [{:id id-1, :name "PRICE", :column "PRICE"}]
             (convert "PRICE")))
      (is (= [{:id id-1, :name "PRICE_2", :column "P2__PRICE"}]
             (convert "PRICE_2"))))))

(deftest ^:parallel stored-dimensions->curated-dimensions-orphaned-test
  (testing "a dimension whose target matches no pair stays orphaned, with a column key that names no column, also
            when a column has the name of its Field or of the dimension"
    (let [convert (fn [dimension mapping-target]
                    (first (curated/stored-dimensions->curated-dimensions
                            [(stored-dimension (assoc dimension :id id-1))]
                            (when mapping-target
                              [{:type :table, :dimension-id id-1, :target mapping-target}])
                            [own-pair]
                            {10 "CATEGORY", 30 "EMAIL"})))]
      (is (= {:id id-1, :name "CATEGORY", :column id-1}
             (convert {:name "CATEGORY"} (target {:source-field 31} 10))))
      (is (= {:id id-1, :name "CATEGORY", :column id-1}
             (convert {:name "CATEGORY"} (target {} 99))))
      (testing "and so does a dimension with no mapping"
        (is (= {:id id-1, :name "CATEGORY", :column id-1}
               (convert {:name "CATEGORY"} nil))))
      (testing "and it resolves as orphaned"
        (let [curated (convert {:name "CATEGORY"} (target {} 99))]
          (is (=? {:dimensions         [{:id id-1, :status :status/orphaned}]
                   :dimension-mappings []}
                  (curated/resolve-curated-dimensions [curated] [own-pair]))))))))

(deftest ^:parallel stored-dimensions->curated-dimensions-without-columns-test
  (let [convert (fn [dimension mapping-target field-name]
                  (first (curated/stored-dimensions->curated-dimensions
                          [(stored-dimension (assoc dimension :id id-1))]
                          (when mapping-target
                            [{:type :table, :dimension-id id-1, :target mapping-target}])
                          []
                          field-name)))]
    (testing "with no columns to match against, a dimension gets its column key from the names of its Fields"
      (is (= {:id id-1, :name "customer_email", :column "EMAIL", :fk "USER_ID"}
             (convert {:name "customer_email"} (target {:source-field 31} 30) {30 "EMAIL", 31 "USER_ID"})))
      (testing "with the join alias of the target, or of its foreign key"
        (is (= {:id id-1, :name "EAN", :column "EAN", :join-alias "P"}
               (convert {:name "EAN"} (target {:join-alias "P"} 20) {20 "EAN"})))
        (is (= {:id id-1, :name "EMAIL", :column "EMAIL", :fk "USER_ID", :join-alias "O"}
               (convert {:name "EMAIL"} (target {:source-field 31, :source-field-join-alias "O"} 30)
                        {30 "EMAIL", 31 "USER_ID"}))))
      (testing "with the name the target gives for its foreign key, which is the alias of a Card's column"
        (is (= {:id id-1, :name "EMAIL", :column "EMAIL", :fk "O2__USER_ID"}
               (convert {:name "EMAIL"} (target {:source-field 31, :source-field-name "O2__USER_ID"} 30)
                        {30 "EMAIL", 31 "USER_ID"}))))
      (testing "with the name in a target that refers to its column by name"
        (is (= {:id id-1, :name "total", :column "TOTAL"}
               (convert {:name "total"} (target {:base-type :type/Float} "TOTAL") {})))))
    (testing "when the Field of the column is gone, the stored name of the dimension names the column"
      (is (= {:id id-1, :name "EMAIL", :column "EMAIL", :fk "USER_ID"}
             (convert {:name "EMAIL"} (target {:source-field 31} 30) {31 "USER_ID"}))))
    (testing "when the foreign key Field is gone, the key still names a foreign key, so that it is not a column of the
              metric's own table"
      (is (= {:id id-1, :name "CATEGORY", :column "CATEGORY", :fk "field-31"}
             (convert {:name "CATEGORY"} (target {:source-field 31} 10) {10 "CATEGORY"}))))
    (testing "a dimension with no mapping is converted from its name"
      (is (= {:id id-1, :name "CATEGORY", :column "CATEGORY"}
             (convert {:name "CATEGORY"} nil {}))))))
