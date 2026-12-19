(ns metabase.indexed-entities.field-index-test
  (:require
   [clojure.test :refer :all]
   [metabase.events.test-util :as events.tu]
   [metabase.indexed-entities.models.record-index :as record-index]
   [metabase.indexed-entities.task.index-values :as task.index-values]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- source-error
  "The `:error` of the index source of the Field `table`.`field` of the current dataset."
  [table field]
  (:error (record-index/field-index-source (mt/id table field))))

(deftest indexable-field-error-test
  (testing "a text Field of a Table with one integer primary key can be indexed"
    (is (nil? (source-error :venues :name))))
  (testing "a Field that is not text cannot"
    (is (= "Only text fields can be searched by." (source-error :venues :price))))
  (testing "a Table without exactly one primary key cannot"
    (mt/with-temp-vals-in-db :model/Field (mt/id :venues :id) {:semantic_type nil}
      (is (= "The table must have exactly one primary key." (source-error :venues :name)))))
  (testing "a Table whose primary key is not an integer cannot"
    (mt/with-temp-vals-in-db :model/Field (mt/id :categories :id) {:semantic_type nil}
      (mt/with-temp-vals-in-db :model/Field (mt/id :categories :name) {:semantic_type :type/PK}
        (is (= "The primary key of the table must be an integer." (source-error :categories :name))))))
  (testing "a Field of a hidden Table cannot"
    (mt/with-temp-vals-in-db :model/Table (mt/id :venues) {:data_layer :hidden}
      (is (= "The table of the field is not available." (source-error :venues :name))))))

(defn- field-index
  "The RecordIndex of the Field with `field-id`, or nil."
  [field-id]
  (t2/select-one :model/RecordIndex :field_id field-id))

(defn- built-field-index
  "The RecordIndex of the Field with `field-id` once its build, which runs on another thread, has left its initial
  state, or the last one read after 30 seconds."
  [field-id]
  (loop [tries 300]
    (let [index (field-index field-id)]
      (if (or (zero? tries) (and index (not= "initial" (:state index))))
        index
        (do (Thread/sleep 100)
            (recur (dec tries)))))))

(deftest put-field-search-indexed-test
  (mt/with-temp-copy-of-db
    (let [field-id (mt/id :venues :name)]
      (testing "turning search_indexed on indexes the rows of the Table by the Field"
        (is (=? {:search_indexed true}
                (mt/user-http-request :crowberto :put 200 (str "field/" field-id) {:search_indexed true})))
        (let [index (built-field-index field-id)]
          (is (=? {:state "indexed" :model_id nil :creator_id (mt/user->id :crowberto)} index))
          (is (= {1 "Red Medicine" 2 "Stout Burgers & Beers"}
                 (into {}
                       (comp (filter (comp #{1 2} :model_pk)) (map (juxt :model_pk :name)))
                       (t2/select :model/RecordIndexValue :model_index_id (:id index)))))
          (is (= 100 (t2/count :model/RecordIndexValue :model_index_id (:id index))))))
      (testing "turning it on again changes nothing"
        (let [index-id (:id (field-index field-id))]
          (mt/user-http-request :crowberto :put 200 (str "field/" field-id) {:search_indexed true})
          (is (= [index-id] (t2/select-pks-vec :model/RecordIndex :field_id field-id)))))
      (testing "turning it off deletes the index and its values"
        (let [index-id (:id (field-index field-id))]
          (mt/user-http-request :crowberto :put 200 (str "field/" field-id) {:search_indexed false})
          (is (nil? (field-index field-id)))
          (is (zero? (t2/count :model/RecordIndexValue :model_index_id index-id)))))
      (testing "a Field that cannot be indexed is refused"
        (is (= "Only text fields can be searched by."
               (mt/user-http-request :crowberto :put 400 (str "field/" (mt/id :venues :price)) {:search_indexed true})))
        (is (nil? (field-index (mt/id :venues :price))))))))

(deftest reconcile-field-indexes-test
  (mt/with-model-cleanup [:model/RecordIndex]
    (mt/with-dynamic-fn-redefs [task.index-values/schedule-and-build! (constantly nil)]
      (let [on  (mt/id :venues :name)
            off (mt/id :categories :name)]
        (mt/with-temp-vals-in-db :model/Field on {:search_indexed true}
          (record-index/create-field-indexes! [{:field_id off}])
          (task.index-values/reconcile-field-indexes! [on off] nil)
          (testing "a Field whose search_indexed is on gets an index, without a creator when no user asked"
            (is (=? {:state "initial" :creator_id nil} (field-index on))))
          (testing "a Field whose search_indexed is off loses its index"
            (is (nil? (field-index off)))))))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (let [field-ids [(mt/id :venues :name) (mt/id :categories :name) (mt/id :users :name) (mt/id :venues :id)
                   (mt/id :checkins :id) (mt/id :users :id)]]
    (mt/with-model-cleanup [:model/RecordIndex]
      (mt/with-dynamic-fn-redefs [task.index-values/schedule-and-build! (constantly nil)]
        (let [counted (fn [f]
                        (f 1)
                        (is (= (f 2) (f 6))))
              clean!  #(when-let [ids (seq (t2/select-pks-vec :model/RecordIndex :field_id [:in field-ids]))]
                         (record-index/delete-model-indexes! (vec ids)))]
          (testing "creating the indexes of Fields"
            (counted (fn [n]
                       (clean!)
                       (events.tu/statement-count!
                        #(record-index/create-field-indexes! (mapv (fn [id] {:field_id id}) (take n field-ids)))))))
          (testing "reconciling the indexes of Fields"
            (let [[f1 f2 f3 f4 f5 f6] field-ids]
              (mt/with-temp-vals-in-db :model/Field f1 {:search_indexed true}
                (mt/with-temp-vals-in-db :model/Field f2 {:search_indexed true}
                  (mt/with-temp-vals-in-db :model/Field f3 {:search_indexed true}
                    (mt/with-temp-vals-in-db :model/Field f4 {:search_indexed true}
                      (mt/with-temp-vals-in-db :model/Field f5 {:search_indexed true}
                        (mt/with-temp-vals-in-db :model/Field f6 {:search_indexed true}
                          (counted (fn [n]
                                     (clean!)
                                     (events.tu/statement-count!
                                      #(task.index-values/reconcile-field-indexes! (take n field-ids) nil)))))))))))))))))
