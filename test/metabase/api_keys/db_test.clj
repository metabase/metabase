(ns metabase.api-keys.db-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [java-time.api :as t]
   [metabase.api-keys.core :as-alias api-keys]
   [metabase.api-keys.db :as api-keys.db]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- last-used-at [api-key-id]
  (t2/select-one-fn :last_used_at :model/ApiKey :id api-key-id))

(defn- temp-key-opts []
  {::api-keys/unhashed-key (str "mb_" (mt/random-name))
   :name                   (mt/random-name)
   :user_id                (mt/user->id :crowberto)
   :creator_id             (mt/user->id :crowberto)
   :updated_by_id          (mt/user->id :crowberto)})

(defn- now
  "Truncated to microseconds to match real DB storage precision; H2 alone preserves nanoseconds."
  []
  (-> (t/instant) (t/truncate-to :micros) (t/offset-date-time (t/zone-offset 0))))

(deftest update-api-keys-last-used-at!-updates-available-keys-test
  (testing "nothing is skipped, and every key updates, when nothing else holds the rows"
    (mt/with-temp [:model/ApiKey {id-1 :id} (temp-key-opts)
                   :model/ApiKey {id-2 :id} (temp-key-opts)]
      (let [ts      (now)
            skipped (api-keys.db/update-api-keys-last-used-at! {id-1 ts, id-2 ts})]
        (is (= {} skipped))
        (is (= ts (last-used-at id-1)))
        (is (= ts (last-used-at id-2)))))))

(deftest update-api-keys-last-used-at!-skips-busy-keys-test
  (testing "a key the lock step excludes is skipped and returned to the caller; unrelated keys still update"
    (mt/with-temp [:model/ApiKey {available :id} (temp-key-opts)
                   :model/ApiKey {busy :id} (temp-key-opts)]
      (let [ts (now)]
        (mt/with-dynamic-fn-redefs [api-keys.db/lock-available-key-ids (fn [ids] (remove #{busy} ids))]
          (let [skipped (api-keys.db/update-api-keys-last-used-at! {available ts, busy ts})]
            (is (= {busy ts} skipped))
            (is (= ts (last-used-at available)))
            (is (nil? (last-used-at busy)))))))))

(deftest update-api-keys-last-used-at!-drops-deleted-keys-test
  (testing "an id the lock step excludes because the key was deleted is dropped, not retried"
    (mt/with-temp [:model/ApiKey {available :id} (temp-key-opts)]
      (let [ts         (now)
            deleted-id Integer/MAX_VALUE
            skipped    (api-keys.db/update-api-keys-last-used-at! {available ts, deleted-id ts})]
        (is (= {} skipped) "the deleted id is dropped, not carried forward for another retry")
        (is (= ts (last-used-at available)))))))

(deftest user-types-partitions-test
  (let [user-ids (mapv mt/user->id [:rasta :lucky :crowberto :trashbird])
        single   (api-keys.db/user-types user-ids)]
    (is (= (set user-ids) (set (keys single))))
    (is (= single (mt/with-partition-size 2
                    (api-keys.db/user-types user-ids))))))

(deftest lock-admin-listed-api-keys-partitions-test
  (mt/with-temp [:model/ApiKey {active-1 :id} (temp-key-opts)
                 :model/ApiKey {active-2 :id} (temp-key-opts)
                 :model/ApiKey {active-3 :id} (temp-key-opts)
                 :model/ApiKey {paused-1 :id} (assoc (temp-key-opts) :paused_at (now) :paused_by_id (mt/user->id :crowberto))
                 :model/ApiKey {paused-2 :id} (assoc (temp-key-opts) :paused_at (now) :paused_by_id (mt/user->id :crowberto))
                 :model/ApiKey {paused-3 :id} (assoc (temp-key-opts) :paused_at (now) :paused_by_id (mt/user->id :crowberto))]
    (let [ids    [active-1 paused-1 active-2 paused-2 active-3 paused-3]
          locked (fn [lock-fn] (t2/with-transaction [_conn] (set (map :id (lock-fn ids)))))]
      (doseq [[lock-fn expected] [[api-keys.db/lock-active-admin-listed-api-keys #{active-1 active-2 active-3}]
                                  [api-keys.db/lock-paused-admin-listed-api-keys #{paused-1 paused-2 paused-3}]]]
        (is (= expected (locked lock-fn)))
        (is (= expected (mt/with-partition-size 2 (locked lock-fn))))))))
