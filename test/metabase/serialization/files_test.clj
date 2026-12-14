(ns metabase.serialization.files-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.files :as serialization.files]
   [metabase.util.match :as match]))

(defn datastructure-node-types
  [coll]
  (set (match/match-all coll x (type x))))

(def example-card
  {:source_card_id         "skoPT2xiuEcUV8vFkHE6S",
   :table_id               ["Internal Metabase Database" "public" "v_alerts"],
   :card_schema            23,
   :database_id            "Internal Metabase Database",
   :collection_id          "vG58R8k-QddHWA7_47umn",
   :query_type             :query,
   :name                   "Active alerts",
   :type                   :question,
   :creator_id             "crowberto@metabase.com",
   :dataset_query          {:lib/type :mbql/query,
                            :stages   [{:source-card "skoPT2xiuEcUV8vFkHE6S",
                                        :aggregation [[:count {}]],
                                        :filters     [[:=
                                                       {}
                                                       [:field
                                                        {:effective-type :type/Boolean, :base-type :type/Boolean}
                                                        ["Internal Metabase Database" "public" "v_alerts" "archived"]]
                                                       false]],
                                        :joins       [{:lib/type    :mbql/join,
                                                       :alias       "People - Creator",
                                                       :conditions  [[:=
                                                                      {}
                                                                      [:field
                                                                       {:effective-type :type/Integer, :base-type :type/Integer}
                                                                       ["Internal Metabase Database" "public" "v_alerts" "creator_id"]]
                                                                      [:field
                                                                       {:effective-type :type/Integer,
                                                                        :base-type      :type/Integer,
                                                                        :join-alias     "People - Creator"}
                                                                       ["Internal Metabase Database" "public" "v_users" "user_id"]]]],
                                                       :fields      :none,
                                                       :stages      [{:source-card "0wVIfjBJWclD0lKeABYYl", :lib/type :mbql.stage/mbql}],
                                                       :strategy    :left-join}]
                                        :lib/type    :mbql.stage/mbql}],
                            :database "Internal Metabase Database"},
   :parameter_mappings     [],
   :serdes/meta            [{:model "Card", :id "JPERH6xYVcj3m2Zw0YVY1", :label "active_alerts"}],
   :display                :scalar,
   :entity_id              "JPERH6xYVcj3m2Zw0YVY1",
   :visualization_settings {:table.cell_column "recipient_external", :table.pivot_column "name", :column_settings nil},
   :metabase_version       "v0.58.0-SNAPSHOT (86dcec8)",
   :parameters             [],
   :dashboard_id           "DHMhMa1FYxiyIgM7_xdgR",
   :created_at             "2023-06-15T01:56:06.29029Z"})

(def expected-yaml
  "name: Active alerts
entity_id: JPERH6xYVcj3m2Zw0YVY1
created_at: '2023-06-15T01:56:06.29029Z'
creator_id: crowberto@metabase.com
display: scalar
collection_id: vG58R8k-QddHWA7_47umn
query_type: query
database_id: Internal Metabase Database
table_id:
- Internal Metabase Database
- public
- v_alerts
parameters: []
parameter_mappings: []
dataset_query:
  database: Internal Metabase Database
  stages:
  - aggregation:
    - - count
      - {}
    filters:
    - - =
      - {}
      - - field
        - base-type: type/Boolean
          effective-type: type/Boolean
        - - Internal Metabase Database
          - public
          - v_alerts
          - archived
      - false
    joins:
    - alias: People - Creator
      conditions:
      - - =
        - {}
        - - field
          - base-type: type/Integer
            effective-type: type/Integer
          - - Internal Metabase Database
            - public
            - v_alerts
            - creator_id
        - - field
          - base-type: type/Integer
            effective-type: type/Integer
            join-alias: People - Creator
          - - Internal Metabase Database
            - public
            - v_users
            - user_id
      fields: none
      stages:
      - source-card: 0wVIfjBJWclD0lKeABYYl
        lib/type: mbql.stage/mbql
      strategy: left-join
      lib/type: mbql/join
    source-card: skoPT2xiuEcUV8vFkHE6S
    lib/type: mbql.stage/mbql
  lib/type: mbql/query
visualization_settings:
  column_settings: null
  table.cell_column: recipient_external
  table.pivot_column: name
card_schema: 23
serdes/meta:
- id: JPERH6xYVcj3m2Zw0YVY1
  label: active_alerts
  model: Card
dashboard_id: DHMhMa1FYxiyIgM7_xdgR
metabase_version: v0.58.0-SNAPSHOT (86dcec8)
source_card_id: skoPT2xiuEcUV8vFkHE6S
type: question
")

(deftest serialization-deep-sort-test
  (testing "Sorting applies to all levels of nested data structures"
    (is (= #{java.lang.Boolean
             clojure.lang.PersistentVector
             clojure.lang.PersistentTreeMap                 ; Sorted maps, not unsorted maps
             java.lang.String
             clojure.lang.Keyword}
           (datastructure-node-types
            (serialization.files/serialization-deep-sort
             [[:=
               {}
               [:field
                {:effective-type :type/Boolean, :base-type :type/Boolean}
                ["Internal Metabase Database" "public" "v_alerts" "archived"]]
               false]]
             [:Card :dataset_query :stages :filters]))))
    (is (= #{java.lang.Long
             java.lang.Boolean
             clojure.lang.PersistentVector
             clojure.lang.PersistentTreeMap                 ; Sorted maps, not unsorted maps
             java.lang.String
             clojure.lang.Keyword}
           (datastructure-node-types (serialization.files/serialization-deep-sort example-card [:Card]))))
    (is (= (pr-str (serialization.files/serialization-deep-sort example-card [:Card]))
           (pr-str (serialization.files/serialization-deep-sort (serialization.files/serialization-deep-sort example-card [:Card]) [:Card]))))
    (is (= expected-yaml (serialization/yaml-content example-card)))))

(deftest ^:parallel unreadable-file-problem-test
  (let [problem (fn [yaml]
                  (try
                    (serialization/parse-entity-yaml yaml)
                    nil
                    (catch Exception e
                      (serialization/unreadable-file-problem e))))]
    (testing "a file that is not YAML names where the parser stopped, without quoting the file"
      (is (= {:kind "unreadable-yaml" :key_path [] :message "The file isn't valid YAML at line 3, column 1."}
             (problem "name: x\nnope: [secret\n"))))
    (testing "a file that holds no map says so"
      (is (= {:kind "unreadable-yaml" :key_path [] :message "The file doesn't hold a map of keys and values."}
             (problem "- just\n- a list\n"))))
    (testing "a timestamp that does not parse names its key"
      (is (= {:kind "unreadable-yaml" :key_path ["created_at"] :message "The value of created_at isn't a timestamp."}
             (problem "name: x\ncreated_at: yesterday\n"))))))

(deftest ^:parallel resolve-path-test
  (let [resolve-path @#'serialization.files/resolve-path]
    (testing "basic slugification"
      (let [fns (atom {})]
        (is (= ["my_collection" "some_card"]
               (resolve-path fns [{:label "My Collection" :key "coll-1"}
                                  {:label "Some Card"     :key "card-1"}])))))
    (testing "special characters are replaced with underscores"
      (let [fns (atom {})]
        (is (= ["hello_world_"]
               (resolve-path fns [{:label "Hello World!" :key "a"}])))))
    (testing "slashes are escaped"
      (let [fns (atom {})]
        (is (= ["orders__SLASH__invoices"]
               (resolve-path fns [{:label "Orders/Invoices" :key "a"}])))))
    (testing "backslashes are escaped"
      (let [fns (atom {})]
        (is (= ["c__BACKSLASH__d"]
               (resolve-path fns [{:label "C\\D" :key "a"}])))))
    (testing "deduplication within the same folder"
      (let [fns (atom {})]
        (is (= ["my_card"]
               (resolve-path fns [{:label "My Card" :key "card-1"}])))
        (is (= ["my_card_2"]
               (resolve-path fns [{:label "My Card" :key "card-2"}]))
            "second entity with same name in same folder gets _2 suffix")))
    (testing "same name in different folders does not conflict"
      (let [fns (atom {})]
        (is (= ["folder_a" "readme"]
               (resolve-path fns [{:label "Folder A" :key "f-a"}
                                  {:label "README"   :key "doc-1"}])))
        (is (= ["folder_b" "readme"]
               (resolve-path fns [{:label "Folder B" :key "f-b"}
                                  {:label "README"   :key "doc-2"}]))
            "same leaf name under different parents is fine")))
    (testing "same key with same slug is stable"
      (let [fns (atom {})]
        (is (= ["my_card"]
               (resolve-path fns [{:label "My Card" :key "card-1"}])))
        (is (= ["my_card"]
               (resolve-path fns [{:label "My Card" :key "card-1"}]))
            "re-resolving the same key+label returns the same result")))
    (testing "unicode is preserved"
      (let [fns (atom {})]
        (is (= ["données"]
               (resolve-path fns [{:label "Données" :key "a"}])))))
    (testing "dots are preserved"
      (let [fns (atom {})]
        (is (= ["parent.child"]
               (resolve-path fns [{:label "parent.child" :key "a"}])))))
    (testing "duplicate parent folder names with different keys"
      (let [fns (atom {})]
        (is (= ["my_folder" "card_a"]
               (resolve-path fns [{:label "My Folder" :key "folder-1"}
                                  {:label "Card A"    :key "card-a"}])))
        (is (= ["my_folder_2" "card_b"]
               (resolve-path fns [{:label "My Folder" :key "folder-2"}
                                  {:label "Card B"    :key "card-b"}]))
            "second folder with same name gets _2 suffix")
        (is (= ["my_folder_3" "card_c"]
               (resolve-path fns [{:label "My Folder" :key "folder-3"}
                                  {:label "Card C"    :key "card-c"}]))
            "third folder with same name gets _3 suffix")))
    (testing "empty path returns empty vector"
      (let [fns (atom {})]
        (is (= [] (resolve-path fns [])))))
    (testing "same slug under different parent paths does not collide"
      (let [fns (atom {})]
        (is (= ["collections" "transforms" "my_transform"]
               (resolve-path fns [{:label "collections" :key "collections"}
                                  {:label "transforms"  :key "ns-transforms"}
                                  {:label "My Transform" :key "t-1"}])))
        (is (= ["databases" "mydb" "schemas" "transforms" "tables" "target"]
               (resolve-path fns [{:label "databases"  :key "databases"}
                                  {:label "mydb"       :key "db-1"}
                                  {:label "schemas"    :key "schemas"}
                                  {:label "transforms" :key "schema-transforms"}
                                  {:label "tables"     :key "tables"}
                                  {:label "target"     :key "table-1"}]))
            "transforms under databases/.../schemas/ should not get _2 suffix")))))
