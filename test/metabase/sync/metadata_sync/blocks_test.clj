(ns metabase.sync.metadata-sync.blocks-test
  (:require
   [clojure.test :refer :all]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [metabase.sync.metadata-sync.blocks :as blocks]
   [metabase.sync.metadata-sync.tables :as tables]
   [metabase.test :as mt]
   [metabase.util.malli.registry :as mr])
  (:import
   (clojure.lang ExceptionInfo)))

(deftest ^:parallel key-order-test
  (testing "Tables sort by schema, nil first, then by name, compared in Clojure"
    (is (= [[nil "b"] [nil "z"] ["A" "a"] ["a" "a"] ["a" "b"] ["b" "a"]]
           (sort blocks/key-compare [["a" "b"] ["b" "a"] [nil "z"] ["a" "a"] ["A" "a"] [nil "b"]])))))

(def ^:private h1 (apply str (repeat 64 "1")))
(def ^:private h2 (apply str (repeat 64 "2")))

(deftest ^:parallel block-hash-test
  (testing "a block hash is lowercase hex SHA-256"
    (is (re-matches #"[0-9a-f]{64}" (blocks/block-hash [[["s" "t"] h1]]))))
  (testing "the same entries give the same hash"
    (is (= (blocks/block-hash [[["s" "t"] h1]]) (blocks/block-hash [[["s" "t"] h1]]))))
  (testing "names are encoded with their boundaries, so moving a character between them changes the hash"
    (is (not= (blocks/block-hash [[["ab" "c"] h1]]) (blocks/block-hash [[["a" "bc"] h1]])))
    (is (not= (blocks/block-hash [[[nil "ab"] h1]]) (blocks/block-hash [[["" "ab"] h1]]))))
  (testing "a change of a Table's hash, or of the set of Tables, changes the hash"
    (is (not= (blocks/block-hash [[["s" "t"] h1]]) (blocks/block-hash [[["s" "t"] h2]])))
    (is (not= (blocks/block-hash [[["s" "t"] h1]]) (blocks/block-hash [[["s" "t"] h1] [["s" "u"] h1]])))
    (is (not= (blocks/block-hash []) (blocks/block-hash [[["s" "t"] h1]])))))

(defn- entries
  "Sorted `[key hash field-count]` entries for Tables named t000, t001, ... in schema s, with `field-counts`."
  [field-counts]
  (vec (map-indexed (fn [i n] [["s" (format "t%03d" i)] h1 n]) field-counts)))

(defn- block-starts [blocks]
  (mapv :start blocks))

(deftest ^:parallel receiver-blocks-test
  (testing "no Tables give no blocks"
    (is (= [] (blocks/receiver-blocks []))))
  (testing "a block holds at most 100 Tables"
    (let [es (entries (repeat 250 1))]
      (is (= [["s" "t000"] ["s" "t100"] ["s" "t200"]] (block-starts (blocks/receiver-blocks es))))))
  (testing "a block is the start of its first Table and the hash of its entries"
    (let [es (entries [1 1])]
      (is (= [{:start ["s" "t000"] :hash (blocks/block-hash (map (juxt first second) es))}]
             (blocks/receiver-blocks es)))))
  (testing "a block holds at most 2,000 Fields, and a Table is never split"
    (is (= [["s" "t000"] ["s" "t002"]] (block-starts (blocks/receiver-blocks (entries [1000 1000 1]))))))
  (testing "a Table wider than the Field limit is a block by itself"
    (is (= [["s" "t000"] ["s" "t001"] ["s" "t002"]]
           (block-starts (blocks/receiver-blocks (entries [1 5000 1]))))))
  (testing "the limits can be given"
    (is (= [["s" "t000"] ["s" "t002"] ["s" "t003"]]
           (block-starts (blocks/receiver-blocks (entries [1 1 4 2]) {:max-tables 2 :max-fields 5}))))))

(defn- keys-of [entries] (mapv first entries))

(deftest ^:parallel first-request-test
  (testing "with no blocks and no Tables on the sender, nothing differs"
    (is (= {:tables [] :covered [] :more false} (blocks/changes [] {}))))
  (testing "with no blocks, every Table of the sender is sent, and the range is the whole database"
    (let [es (entries [1 1 1])]
      (is (= {:tables (keys-of es) :covered [{:from nil :to nil}] :more false}
             (blocks/changes es {})))
      (is (= {:tables (keys-of es) :covered [{:from nil :to nil}] :more false}
             (blocks/changes es {:blocks []}))))))

(defn- with-hash-of [entries k new-hash]
  (mapv (fn [[ek eh n]] [ek (if (= ek k) new-hash eh) n]) entries))

(deftest ^:parallel blocks-compare-test
  (let [es     (entries (repeat 250 1))
        blocks (blocks/receiver-blocks es)]
    (testing "the same Tables on both sides: nothing differs"
      (is (= {:tables [] :covered [] :more false} (blocks/changes es {:blocks blocks}))))
    (testing "a changed Table sends the whole range of its block, and only that one"
      (let [result (blocks/changes (with-hash-of es ["s" "t150"] h2) {:blocks blocks})]
        (is (= (keys-of (subvec es 100 200)) (:tables result)))
        (is (= [{:from ["s" "t100"] :to ["s" "t200"]}] (:covered result)))
        (is (false? (:more result)))))
    (testing "the first range runs down to the start of the database"
      (is (= {:tables  (into [[nil "first"]] (keys-of (subvec es 0 100)))
              :covered [{:from nil :to ["s" "t100"]}]
              :more    false}
             (blocks/changes (into [[[nil "first"] h1 1]] es) {:blocks blocks}))))
    (testing "the last range runs up to the end of the database"
      (is (= {:tables  (conj (keys-of (subvec es 200)) ["z" "last"])
              :covered [{:from ["s" "t200"] :to nil}]
              :more    false}
             (blocks/changes (conj es [["z" "last"] h1 1]) {:blocks blocks}))))
    (testing "a range with no Tables left on the sender is covered with no Tables, so the receiver retires them"
      (is (= {:tables [] :covered [{:from ["s" "t100"] :to ["s" "t200"]}] :more false}
             (blocks/changes (into (subvec es 0 100) (subvec es 200)) {:blocks blocks}))))
    (testing "the order of the blocks in the request does not matter"
      (is (= {:tables [] :covered [] :more false} (blocks/changes es {:blocks (reverse blocks)}))))))

(deftest ^:parallel soft-limit-test
  (testing "the response stops at the first Table boundary past the soft limit, and the covered range stops there too"
    (is (= {:tables  [["s" "t000"] ["s" "t001"] ["s" "t002"]]
            :covered [{:from nil :to ["s" "t003"]}]
            :more    true}
           (blocks/changes (entries [4 4 4 4]) {:field-limit 10}))))
  (testing "a Table wider than the limit is sent whole"
    (is (= {:tables [["s" "t000"]] :covered [{:from nil :to nil}] :more false}
           (blocks/changes (entries [50]) {:field-limit 10}))))
  (testing "a differing range after the stop is not covered"
    (let [es      (entries (repeat 300 1))
          blocks  (blocks/receiver-blocks es)
          sender (-> es (with-hash-of ["s" "t000"] h2) (with-hash-of ["s" "t250"] h2))]
      (is (= {:tables  (keys-of (subvec es 0 100))
              :covered [{:from nil :to ["s" "t100"]}]
              :more    true}
             (blocks/changes sender {:blocks blocks :field-limit 100})))))
  (testing (str "a range whose first Table alone passes the limit also sends the next Table, so a response always "
                "gets past it")
    (is (= {:tables [["s" "t000"] ["s" "t001"]] :covered [{:from nil :to ["s" "t002"]}] :more true}
           (blocks/changes (entries [50 1 1]) {:field-limit 10}))))
  (testing "a Table with no Fields weighs one Field, so a response holds a bounded number of Tables"
    (is (= {:tables  (keys-of (subvec (entries (repeat 50 0)) 0 10))
            :covered [{:from nil :to ["s" "t010"]}]
            :more    true}
           (blocks/changes (entries (repeat 50 0)) {:field-limit 10}))))
  (testing "the default soft limit is 20,000 Fields"
    (is (= 20000 blocks/response-field-limit))
    (is (= 2 (count (:tables (blocks/changes (entries [19999 1 1]) {})))))))

(deftest an-answer-at-the-limit-compares-no-more-ranges-test
  (let [es       (entries (repeat 300 1))
        blocks   (blocks/receiver-blocks es)
        sender   (with-hash-of es ["s" "t000"] h2)
        hashed   (atom 0)
        original (mt/original-fn #'blocks/block-hash)]
    (mt/with-dynamic-fn-redefs [blocks/block-hash (fn [entries] (swap! hashed inc) (original entries))]
      (testing "once an answer reaches its limit, the ranges after it are not hashed: the answer has `:more` already"
        (is (=? {:more true} (blocks/changes sender {:blocks blocks :field-limit 50})))
        (is (= 1 @hashed))))))

;;; ------------------------------------------------ Properties ------------------------------------------------

(def ^:private gen-key
  "Table keys from small alphabets, so that keys share prefixes and schemas, and some schemas are nil."
  (gen/tuple (gen/one-of [(gen/return nil) (gen/elements ["" "a" "ab" "b"])])
             (gen/fmap #(apply str %) (gen/vector (gen/elements [\a \b \B \c]) 1 3))))

(def ^:private gen-table
  "A Table's hash and Field count."
  (gen/tuple (gen/elements ["h1" "h2" "h3"]) (gen/choose 1 10)))

(def ^:private gen-state
  "A Database's Tables: key -> [hash field-count]."
  (gen/map gen-key gen-table {:max-elements 60}))

(defn- sorted-entries
  "The `[key hash field-count]` entries of `state`, sorted."
  [state]
  (mapv (fn [[k [h n]]] [k h n]) (sort-by key blocks/key-compare state)))

(def ^:private small-blocks
  "Block limits small enough to give several blocks with few Tables. The response limit stays above a block's Fields,
  as the real limits do, so a response always gets past the block it repeats."
  {:max-tables 3 :max-fields 15})

(def ^:private small-field-limit 20)

(defn- in-covered? [covered k]
  (some (fn [{:keys [from to]}]
          (and (or (nil? from) (not (neg? (blocks/key-compare k from))))
               (or (nil? to) (neg? (blocks/key-compare k to)))))
        covered))

(defn- apply-response
  "`receiver` after it merges the response: sent Tables take the sender's values, and other Tables inside `covered` are
  retired."
  [receiver sender {:keys [tables covered]}]
  (let [sent (set tables)]
    (merge (into {} (remove (fn [[k _]] (and (in-covered? covered k) (not (sent k))))) receiver)
           (select-keys sender tables))))

(deftest ^:parallel min-tables-test
  (testing "with `:min-tables`, a differing range sends at least that many of its Tables before it stops at the limit"
    (is (= {:tables  [["s" "t000"] ["s" "t001"] ["s" "t002"]]
            :covered [{:from nil :to ["s" "t003"]}]
            :more    true}
           (blocks/changes (entries [50 50 50 50]) {:field-limit 10 :min-tables 3}))))
  (testing "a range with fewer Tables is sent whole"
    (is (= {:tables [["s" "t000"] ["s" "t001"]] :covered [{:from nil :to nil}] :more false}
           (blocks/changes (entries [50 50]) {:field-limit 10 :min-tables 3})))))

(defspec ^:parallel a-new-table-changes-one-block-test 200
  (prop/for-all [state gen-state
                 new-key gen-key
                 new-table gen-table]
    (let [blocks  (blocks/receiver-blocks (sorted-entries state) small-blocks)
          sender (assoc state new-key new-table)]
      (= (if (= (first new-table) (first (state new-key))) 0 1)
         (count (:covered (blocks/changes (sorted-entries sender) {:blocks blocks :field-limit Long/MAX_VALUE})))))))

(defspec ^:parallel every-key-falls-in-exactly-one-range-test 200
  (prop/for-all [state gen-state
                 ks    (gen/vector gen-key 1 20)]
    (let [ranges (#'blocks/ranges (blocks/receiver-blocks (sorted-entries state) small-blocks))]
      (every? (fn [k] (= 1 (count (filter #(in-covered? [%] k) ranges)))) ks))))

(defspec ^:parallel covered-ranges-hold-only-sent-tables-test 200
  (prop/for-all [receiver gen-state
                 sender  gen-state]
    (let [{:keys [tables covered]} (blocks/changes (sorted-entries sender)
                                                   {:blocks      (blocks/receiver-blocks (sorted-entries receiver)
                                                                                         small-blocks)
                                                    :field-limit small-field-limit})
          sent                     (set tables)]
      (testing (str "a Table of the sender inside a covered range was sent, so the receiver never retires one it has "
                    "not seen")
        (every? (fn [[k]] (or (not (in-covered? covered k)) (sent k))) (sorted-entries sender))))))

(defspec ^:parallel copies-end-with-the-receiver-equal-to-the-sender-test 200
  (prop/for-all [receiver gen-state
                 sender  gen-state]
    (loop [receiver receiver rounds 0]
      (let [response  (blocks/changes (sorted-entries sender)
                                      {:blocks      (blocks/receiver-blocks (sorted-entries receiver)
                                                                            small-blocks)
                                       :field-limit small-field-limit})
            receiver' (apply-response receiver sender response)]
        (cond
          (not (:more response)) (= (update-vals sender first) (update-vals receiver' first))
          (> rounds 100)         false
          :else                  (recur receiver' (inc rounds)))))))

(defn- copy-rounds
  "Copy `sender` into `receiver` with block and response limits `opts`. Returns the number of rounds until `more` is
  false, or nil when the copy does not end in 100 rounds or ends with the receiver not equal to the sender."
  [receiver sender {:keys [field-limit] :as opts}]
  (loop [receiver receiver rounds 1]
    (let [response  (blocks/changes (sorted-entries sender)
                                    {:blocks      (blocks/receiver-blocks (sorted-entries receiver) opts)
                                     :field-limit field-limit})
          receiver' (apply-response receiver sender response)]
      (cond
        (not (:more response)) (when (= (update-vals sender first) (update-vals receiver' first)) rounds)
        (> rounds 100)         nil
        :else                  (recur receiver' (inc rounds))))))

(deftest ^:parallel wide-last-table-does-not-stall-test
  (testing "the receiver's last Table is wider than the soft limit and the sender has new Tables after it"
    (let [receiver {["s" "a"] ["h1" 1] ["s" "wide"] ["h1" 50]}
          sender  (into receiver (for [i (range 5)] [["t" (str "new" i)] ["h1" 4]]))]
      (is (some? (copy-rounds receiver sender (assoc small-blocks :field-limit small-field-limit))))))
  (testing "progress needs a block of several Tables to have fewer Fields than a response"
    (is (< blocks/max-block-fields blocks/response-field-limit))))

(def ^:private gen-wide-table
  "A Table's hash and Field count, sometimes wider than a block's and a response's Field limits."
  (gen/tuple (gen/elements ["h1" "h2" "h3"]) (gen/frequency [[9 (gen/choose 1 10)] [1 (gen/choose 16 40)]])))

(defspec ^:parallel copies-with-wide-tables-end-test 200
  (prop/for-all [receiver (gen/map gen-key gen-wide-table {:max-elements 60})
                 sender  (gen/map gen-key gen-wide-table {:max-elements 60})]
    (some? (copy-rounds receiver sender (assoc small-blocks :field-limit small-field-limit)))))

(deftest ^:parallel content-hash-test
  (testing "the order of keys does not matter"
    (is (= (blocks/content-hash {:a 1 :b [{:c 2 :d 3}]})
           (blocks/content-hash (array-map :b [(array-map :d 3 :c 2)] :a 1)))))
  (testing "keyword keys and values are the same as strings, as after a round trip through JSON"
    (is (= (blocks/content-hash {:a :type/Integer :b {:c 1}})
           (blocks/content-hash {"a" "type/Integer" "b" {"c" 1}}))))
  (testing "a change of a value or of the order of a list changes the hash"
    (is (not= (blocks/content-hash {:a 1}) (blocks/content-hash {:a 2})))
    (is (not= (blocks/content-hash [1 2]) (blocks/content-hash [2 1]))))
  (testing "the hash is a lowercase hex SHA-256"
    (is (re-matches #"[0-9a-f]{64}" (blocks/content-hash {:a 1})))))

(deftest a-block-or-range-with-a-key-this-version-does-not-know-is-read-test
  (testing "a block and a range with a key that only a newer version sends are read, so that version is not refused"
    (is (mr/validate ::blocks/block {:start ["PUBLIC" "orders"] :hash "a-hash" :a_later_key 1}))
    (is (mr/validate ::blocks/range {:from nil :to ["PUBLIC" "orders"] :a_later_key 1}))
    (testing "and so is a schema filter"
      (is (mr/validate ::tables/schema-filter {:type "inclusion" :patterns "sales" :a_later_key 1})))))

(deftest ^:parallel malformed-entries-are-refused-test
  (testing "an entry with no hash, or with its values in another order, is an error and not a wrong comparison"
    (is (thrown? ExceptionInfo (blocks/block-hash [[["s" "t"] nil]])))
    (is (thrown? ExceptionInfo (blocks/receiver-blocks [[["s" "t"] 1 h1]])))
    (is (thrown? ExceptionInfo (blocks/changes [[["s" "t"] nil 1]] {:blocks []})))
    (is (thrown? ExceptionInfo (blocks/covered? [{:from "s" :to nil}] ["s" "t"])))))
