(ns metabase.metabot.toolkit.dashboard-write-test
  "The shared dashboard write pipeline, called the way a Metabot tool will call it.
   The dashboard is read without MCP's id resolution, and errors are checked as data, never as MCP's wording.
   MCP's `dashboard_write` tests cover the same paths through that tool."
  (:require
   [clojure.test :refer :all]
   [metabase.metabot.toolkit.dashboard-ops :as dashboard-ops]
   [metabase.metabot.toolkit.dashboard-write :as dashboard-write]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- hydrated
  [dashboard-id]
  (t2/hydrate (t2/select-one :model/Dashboard :id dashboard-id) [:dashcards :series :card] :tabs))

(defn- error-data
  [thunk]
  (try (thunk) nil (catch clojure.lang.ExceptionInfo e (dashboard-ops/error-data e))))

(deftest update-test
  (testing "write! saves the ops and the attributes in one update, and returns the saved dashboard hydrated"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card      card {:name "Orders"}
                     :model/Dashboard dash {:name "Sales"}]
        (is (=? {:dashboard {:name      "Revenue"
                             :dashcards [{:card_id (:id card), :card {:name "Orders"}}]}
                 :effects   {:pushed-dashcard-ids [], :dropped-connections []}}
                (dashboard-write/write! {:dashboard (hydrated (:id dash))
                                         :attrs     {:name "Revenue"}
                                         :ops       [{:op "add_card" :id -1 :card_id (:id card)}]})))
        (is (=? {:name "Revenue", :dashcards [{:card_id (:id card)}]}
                (hydrated (:id dash))))))))

(deftest dry-run-test
  (testing "with validate-only? write! returns what the save would produce, shaped the same, and writes nothing"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card      card {:name "Orders"}
                     :model/Dashboard dash {:name "Sales"}]
        (is (=? {:dashboard {:name      "Revenue"
                             :dashcards [{:id -1, :card_id (:id card), :card {:name "Orders"}}]}}
                (dashboard-write/write! {:dashboard      (hydrated (:id dash))
                                         :attrs          {:name "Revenue"}
                                         :ops            [{:op "add_card" :id -1 :card_id (:id card)}]
                                         :validate-only? true})))
        (is (=? {:name "Sales", :dashcards empty?}
                (hydrated (:id dash))))))))

(deftest create-test
  (testing "without a dashboard write! creates one with its ops applied"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card card {}]
        (let [{dash :dashboard} (dashboard-write/write! {:attrs {:name "Created by the toolkit"}
                                                         :ops   [{:op "add_card" :id -1 :card_id (:id card)}]})]
          (try
            (is (=? {:name "Created by the toolkit", :dashcards [{:card_id (:id card)}]}
                    dash))
            (finally
              (t2/delete! :model/Dashboard :id (:id dash))))))))
  (testing "an invalid op creates nothing"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [dash-name "Never created by the toolkit"]
        (is (=? {::dashboard-ops/error :invalid-op, :op-index 0}
                (error-data #(dashboard-write/write! {:attrs {:name dash-name} :ops [{:op "frobnicate"}]}))))
        (is (not (t2/exists? :model/Dashboard :name dash-name)))))))

(deftest create-read-back-failure-test
  (testing "a create whose read back fails leaves nothing behind, so the error it reports is true"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card card {}]
        (doseq [ops [nil [{:op "add_card" :id -1 :card_id (:id card)}]]]
          (testing (if ops "with ops" "without ops")
            (let [dash-name "Created then read back by the toolkit"]
              (mt/with-dynamic-fn-redefs [dashboard-write/hydrated
                                          (fn [_] (throw (ex-info "read back failed" {})))]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"read back failed"
                                      (dashboard-write/write! {:attrs {:name dash-name}, :ops ops}))))
              (is (not (t2/exists? :model/Dashboard :name dash-name))))))))))

(deftest malformed-ops-test
  (testing "ops that are not a list fail as :invalid-op on every path, before anything reads them"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
        (doseq [ops            [5 {}]
                validate-only? [true false]]
          (testing (pr-str ops validate-only?)
            (is (=? {::dashboard-ops/error :invalid-op}
                    (error-data #(dashboard-write/write! {:dashboard      (hydrated (:id dash))
                                                          :attrs          {:name "Revenue"}
                                                          :ops            ops
                                                          :validate-only? validate-only?}))))))
        (is (= "Sales" (:name (hydrated (:id dash)))))))))

(deftest invalid-payload-test
  (testing "ops that compile to a payload the save would reject fail with :invalid-payload, before any write"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
        (is (=? {::dashboard-ops/error :invalid-payload, :explanation {:parameters some?}}
                (error-data #(dashboard-write/write!
                              {:dashboard (hydrated (:id dash))
                               :attrs     {}
                               :ops       [{:op "add_parameter" :parameter_id "p" :name "P" :type "not-a-type"}]}))))
        (is (empty? (:parameters (hydrated (:id dash))))))))
  (testing "a create's compiled payload is checked as an update's is, on a dry run as on a save"
    (mt/with-current-user (mt/user->id :crowberto)
      (doseq [validate-only? [true false]]
        (testing (if validate-only? "dry run" "save")
          (is (=? {::dashboard-ops/error :invalid-payload, :explanation {:parameters some?}}
                  (error-data #(dashboard-write/write!
                                {:attrs          {:name "Invalid parameters"}
                                 :ops            [{:op "add_parameter" :parameter_id "p" :name "P" :type "not-a-type"}]
                                 :validate-only? validate-only?}))))))
      (is (not (t2/exists? :model/Dashboard :name "Invalid parameters"))))))

(deftest missing-attrs-test
  (testing "attrs left out are none, so an update with only ops saves them and a create reports its missing name"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
        (is (=? {:dashboard {:name "Sales", :dashcards [{:visualization_settings {:text "Hello"}}]}}
                (dashboard-write/write! {:dashboard (hydrated (:id dash))
                                         :ops       [{:op "add_text" :id -1 :markdown "Hello"}]}))))
      (is (=? {::dashboard-ops/error :invalid-payload, :explanation {:name some?}}
              (error-data #(dashboard-write/write! {:ops [{:op "add_text" :id -1 :markdown "Hello"}]})))))))

(deftest unreadable-card-test
  (testing "a card the user cannot read is refused as unknown, before any write"
    (mt/with-temp [:model/Collection collection {}
                   :model/Card       card       {:collection_id (:id collection)}
                   :model/Dashboard  dash       {:name "Sales"}]
      (mt/with-non-admin-groups-no-collection-perms collection
        (mt/with-current-user (mt/user->id :rasta)
          (is (=? {::dashboard-ops/error :unknown-card, :card-id (:id card)}
                  (error-data #(dashboard-write/write! {:dashboard      (hydrated (:id dash))
                                                        :attrs          {}
                                                        :ops            [{:op "add_card" :id -1 :card_id (:id card)}]
                                                        :validate-only? true})))))))))

(deftest save-without-ops-checks-what-a-dry-run-checks-test
  (testing "a save without ops refuses the attributes its dry run refuses, before any write"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
        (doseq [validate-only? [true false]]
          (testing (if validate-only? "dry run" "save")
            (is (=? {::dashboard-ops/error :invalid-payload, :explanation {:cache_ttl some?}}
                    (error-data #(dashboard-write/write! {:dashboard      (hydrated (:id dash))
                                                          :attrs          {:cache_ttl 0}
                                                          :validate-only? validate-only?}))))))
        (is (nil? (:cache_ttl (hydrated (:id dash))))))))
  (testing "a create is held to what creating a dashboard requires, with or without ops"
    (mt/with-current-user (mt/user->id :crowberto)
      (doseq [ops            [nil [{:op "add_text" :id -1 :markdown "hi"}]]
              validate-only? [true false]]
        (testing (pr-str ops validate-only?)
          (is (=? {::dashboard-ops/error :invalid-payload, :explanation {:name some?}}
                  (error-data #(dashboard-write/write! {:attrs          {:description "No name"}
                                                        :ops            ops
                                                        :validate-only? validate-only?})))))
        (is (not (t2/exists? :model/Dashboard :description "No name")))))))

(deftest save-without-ops-keeps-the-layout-test
  (testing "a save without ops changes the attributes and leaves the dashcards as they are"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card          card {}
                     :model/Dashboard     dash {:name "Sales"}
                     :model/DashboardCard dc   {:dashboard_id (:id dash), :card_id (:id card)}]
        (is (=? {:dashboard {:name "Revenue", :dashcards [{:id (:id dc)}]}
                 :effects   {}}
                (dashboard-write/write! {:dashboard (hydrated (:id dash)), :attrs {:name "Revenue"}})))))))

(deftest permission-is-checked-first-test
  (testing "a user who may not write is refused before anything else is checked, on a dry run and a save alike"
    (mt/with-temp [:model/Collection collection {}
                   :model/Dashboard  dash       {:name "Sales", :collection_id (:id collection)}]
      (mt/with-non-admin-groups-no-collection-perms collection
        (mt/with-current-user (mt/user->id :rasta)
          (doseq [validate-only? [true false]]
            (testing (if validate-only? "dry run" "save")
              (testing "update"
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions to do that."
                                      (dashboard-write/write! {:dashboard      (hydrated (:id dash))
                                                               :attrs          {:cache_ttl 0}
                                                               :validate-only? validate-only?}))))
              (testing "create"
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions to do that."
                                      (dashboard-write/write! {:attrs          {:name          "New"
                                                                                :collection_id (:id collection)
                                                                                :cache_ttl     0}
                                                               :validate-only? validate-only?}))))))
          (is (=? {:name "Sales"} (hydrated (:id dash))))
          (is (not (t2/exists? :model/Dashboard :name "New"))))))))

(deftest layout-keys-in-attrs-are-refused-test
  (testing "ops edit the layout and parameters, so attributes carrying them are refused on every path"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card          card {}
                     :model/Dashboard     dash {:name "Sales"}
                     :model/DashboardCard dc   {:dashboard_id (:id dash), :card_id (:id card)}]
        (doseq [k              [:dashcards :parameters :tabs]
                dashboard      [nil (hydrated (:id dash))]
                validate-only? [true false]]
          (testing (pr-str k (some? dashboard) validate-only?)
            (is (=? {::dashboard-ops/error :invalid-payload, :explanation {k some?}}
                    (error-data #(dashboard-write/write! {:dashboard      dashboard
                                                          :attrs          {:name "With layout", k []}
                                                          :validate-only? validate-only?}))))))
        (is (=? {:name "Sales", :dashcards [{:id (:id dc)}]} (hydrated (:id dash))))
        (is (not (t2/exists? :model/Dashboard :name "With layout"))))))
  (testing "an update refuses an attribute it doesn't know"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
        (is (=? {::dashboard-ops/error :invalid-payload, :explanation {:nmae some?}}
                (error-data #(dashboard-write/write! {:dashboard (hydrated (:id dash)), :attrs {:nmae "Typo"}}))))))))

(deftest ops-shape-is-checked-before-permission-test
  (testing "a malformed op fails as :invalid-op even for a user who may not write, since it needs no dashboard"
    (mt/with-temp [:model/Collection collection {}
                   :model/Dashboard  dash       {:name "Sales", :collection_id (:id collection)}]
      (mt/with-non-admin-groups-no-collection-perms collection
        (mt/with-current-user (mt/user->id :rasta)
          (is (=? {::dashboard-ops/error :invalid-op}
                  (error-data #(dashboard-write/write! {:dashboard (hydrated (:id dash))
                                                        :attrs     {}
                                                        :ops       [{:op "frobnicate"}]})))))))))

(deftest dry-run-keeps-stored-series-rows-test
  (testing "a dry run returns a dashcard's stored series as card rows, as the save reads them back"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card                card    {:name "Orders"}
                     :model/Card                overlay {:name "Overlay"}
                     :model/Dashboard           dash    {:name "Sales"}
                     :model/DashboardCard       dc      {:dashboard_id (:id dash), :card_id (:id card)}
                     :model/DashboardCardSeries _       {:dashboardcard_id (:id dc), :card_id (:id overlay)}]
        (is (=? {:dashboard {:dashcards [{:id (:id dc), :series [{:id (:id overlay), :name "Overlay"}]}]}}
                (dashboard-write/write! {:dashboard      (hydrated (:id dash))
                                         :attrs          {}
                                         :ops            [{:op          "resize"
                                                           :dashcard_id (:id dc)
                                                           :size        {:size_x 6 :size_y 4}}]
                                         :validate-only? true})))))))

(deftest dry-run-overlays-a-stored-card-as-its-row-test
  (testing "a dry run overlaying a card the dashboard shows elsewhere returns its row, readable or not"
    (mt/with-temp [:model/Collection    locked {}
                   :model/Card          hidden {:name "Hidden", :collection_id (:id locked)}
                   :model/Card          card   {:name "Orders"}
                   :model/Dashboard     dash   {:name "Sales"}
                   :model/DashboardCard _      {:dashboard_id (:id dash), :card_id (:id hidden)}
                   :model/DashboardCard dc     {:dashboard_id (:id dash), :card_id (:id card), :row 4}]
      (mt/with-non-admin-groups-no-collection-perms locked
        (mt/with-current-user (mt/user->id :rasta)
          (let [{result :dashboard} (dashboard-write/write! {:dashboard      (hydrated (:id dash))
                                                             :ops            [{:op          "set_series"
                                                                               :dashcard_id (:id dc)
                                                                               :card_ids    [(:id hidden)]}]
                                                             :validate-only? true})]
            (is (=? [{:id (:id hidden), :name "Hidden"}]
                    (:series (u/find-first-map (:dashcards result) [:id] (:id dc)))))))))))

(deftest archived-subscriptions-effect-test
  (testing "a save that archives subscriptions returns readable ones in full and unreadable ones as a bare flag"
    (mt/with-fake-inbox
      (mt/with-temp [:model/Dashboard dash {:name       "Sales"
                                            :parameters [{:id   "gone"
                                                          :name "Gone"
                                                          :slug "gone"
                                                          :type "category"}]}]
        (notification.tu/with-dashboard-notification
          [{own :id} {:dashboard-id           (:id dash)
                      :notification-dashboard {:parameters [{:id "gone", :name "Gone", :value ["a"]}]}
                      :notification           {:creator_id (mt/user->id :rasta)}}]
          (notification.tu/with-dashboard-notification
            [_ {:dashboard-id           (:id dash)
                :notification-dashboard {:parameters [{:id "gone", :name "Gone", :value ["b"]}]}
                :notification           {:creator_id (mt/user->id :crowberto)}}]
            (mt/with-current-user (mt/user->id :rasta)
              (let [archived (-> (dashboard-write/write! {:dashboard (hydrated (:id dash))
                                                          :ops       [{:op "remove_parameter", :parameter_id "gone"}]})
                                 :effects
                                 :archived-subscriptions)]
                (is (=? [{:id own, :readable? true, :already-broken? false}
                         ;; Exact, so an id or the stored filters on the unreadable entry fail the test.
                         (mt/exactly=? {:readable? false})]
                        archived))))))))))
