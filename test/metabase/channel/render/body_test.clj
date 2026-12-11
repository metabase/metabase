(ns metabase.channel.render.body-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.channel.render.body-test]}}}}}}
  (:require
   [clj-http.fake :as fake]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.zip :as zip]
   [hiccup.core :refer [html]]
   [hickory.select :as hik.s]
   [metabase.channel.render.body :as body]
   [metabase.channel.render.core :as channel.render]
   [metabase.channel.render.js.color :as js.color]
   [metabase.channel.render.maps :as maps]
   [metabase.channel.render.style :as style]
   [metabase.config.core :as config]
   [metabase.formatter.core :as formatter]
   [metabase.lib.core :as lib]
   [metabase.notification.payload.execute :as notification.execute]
   [metabase.pulse.render.test-util :as render.tu]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.util.match :as match]))

(set! *warn-on-reflection* true)

(use-fixtures :each
  (fn warn-possible-rebuild
    [thunk]
    (testing "[PRO TIP] If this test fails, you may need to rebuild the bundle with `bun run build-static-viz`\n"
      (thunk))))

(def ^:private pacific-tz "America/Los_Angeles")

(def ^:private test-columns
  [{:name            "ID",
    :display_name    "ID",
    :base_type       :type/BigInteger
    :semantic_type   nil
    :visibility_type :normal}
   {:name            "latitude"
    :display_name    "Latitude"
    :base_type       :type/Float
    :semantic_type   :type/Latitude
    :visibility_type :normal}
   {:name            "last_login"
    :display_name    "Last Login"
    :base_type       :type/DateTime
    :semantic_type   nil
    :visibility_type :normal}
   {:name            "name"
    :display_name    "Name"
    :base_type       :type/Text
    :semantic_type   nil
    :visibility_type :normal}
   {:name            "desc_col"
    :display_name    "Description Column"
    :base_type       :type/Text
    :semantic_type   :type/Description
    :visibility_type :normal}])

(def ^:private example-test-data
  [[1 34.0996 "2014-04-01T08:30:00.0000" "Stout Burgers & Beers" "Desc 1"]
   [2 34.0406 "2014-12-05T15:15:00.0000" "The Apple Pan" "Desc 2"]
   [3 34.0474 "2014-08-01T12:45:00.0000" "The Gorbals" "Desc 3"]
   [4 0       "2018-09-01T19:32:00.0000" "The Tipsy Tardigrade" "Desc 4"]
   [5 nil     "2022-10-12T05:55:00.0000" "The Bungalow" "Desc 5"]])

(defn- col-counts [results]
  (set (map (comp count :row) results)))

(defn- number [num-str num-value]
  (formatter/map->NumericWrapper {:num-str   (str num-str)
                                  :num-value num-value}))

(defn- textwrap [text-str]
  (formatter/->TextWrapper text-str text-str))

(def ^:private default-header-result
  [{:row [(number "ID" "ID") (number "Latitude" "Latitude") "Last Login" "Name" "Description Column"]}
   #{5}])

(defn- prep-for-html-rendering'
  [cols rows]
  (let [results (#'body/prep-for-html-rendering pacific-tz {} {:cols cols :rows rows})]
    [(first results)
     (col-counts results)]))

(def ^:private detail-col      {:name            "detail_col"
                                :display_name    "Details Column"
                                :base_type       :type/Text
                                :semantic_type    nil
                                :visibility_type :details-only})

(def ^:private sensitive-col   {:name            "sensitive_col"
                                :display_name    "Sensitive Column"
                                :base_type       :type/Text
                                :semantic_type    nil
                                :visibility_type :sensitive})

(def ^:private retired-col     {:name            "retired_col"
                                :display_name    "Retired Column"
                                :base_type       :type/Text
                                :semantic_type    nil
                                :visibility_type :retired})

;; Testing the format of headers
(deftest header-result
  (is (= default-header-result
         (prep-for-html-rendering' test-columns example-test-data))))

(deftest header-result-2
  (let [cols-with-details (conj test-columns detail-col)
        data-with-details (mapv #(conj % "Details") example-test-data)]
    (is (= default-header-result
           (prep-for-html-rendering' cols-with-details data-with-details)))))

(deftest header-result-3
  (let [cols-with-sensitive (conj test-columns sensitive-col)
        data-with-sensitive (mapv #(conj % "Sensitive") example-test-data)]
    (is (= default-header-result
           (prep-for-html-rendering' cols-with-sensitive data-with-sensitive)))))

(deftest header-result-4
  (let [columns-with-retired (conj test-columns retired-col)
        data-with-retired    (mapv #(conj % "Retired") example-test-data)]
    (is (= default-header-result
           (prep-for-html-rendering' columns-with-retired data-with-retired)))))

(deftest prefers-col-visualization-settings-for-header
  (testing "Users can give columns custom names. Use those if they exist."
    (let [card    {:visualization_settings
                   {:column_settings {"[\"ref\",[\"field\",321,null]]" {:column_title "Custom Last Login"}
                                      "[\"name\",\"name\"]"            {:column_title "Custom Name"}}}}
          cols    [{:name            "last_login"
                    :display_name    "Last Login"
                    :base_type       :type/DateTime
                    :semantic_type    nil
                    :visibility_type :normal
                    :field_ref       [:field 321 nil]}
                   {:name            "name"
                    :display_name    "Name"
                    :base_type       :type/Text
                    :semantic_type    nil
                    :visibility_type :normal}]]
      (testing "card contains custom column names"
        (is (= {:row       ["Custom Last Login" "Custom Name"]}
               (first (#'body/prep-for-html-rendering pacific-tz
                                                      card
                                                      {:cols cols :rows []})))))
      (testing "card does not contain custom column names"
        (is (= {:row       ["Last Login" "Name"]}
               (first (#'body/prep-for-html-rendering pacific-tz
                                                      {}
                                                      {:cols cols :rows []}))))))))

;; When there are too many columns, #'body/prep-for-html-rendering show narrow it
(deftest narrow-the-columns
  (is (= [{:row [(number "ID" "ID") (number "Latitude" "Latitude")]}
          #{2}]
         (prep-for-html-rendering' (subvec test-columns 0 2) example-test-data))))

;; Basic test that result rows are formatted correctly (dates, floating point numbers etc)
(deftest format-result-rows
  (is (= [{:row [(number "1" 1) "34.09960000° N" "April 1, 2014, 8:30 AM" (textwrap "Stout Burgers & Beers") (textwrap "Desc 1")]}
          {:row [(number "2" 2) "34.04060000° N" "December 5, 2014, 3:15 PM" (textwrap "The Apple Pan") (textwrap "Desc 2")]}
          {:row [(number "3" 3) "34.04740000° N" "August 1, 2014, 12:45 PM" (textwrap "The Gorbals") (textwrap "Desc 3")]}
          {:row [(number "4" 4)  "0.00000000° N" "September 1, 2018, 7:32 PM" (textwrap "The Tipsy Tardigrade") (textwrap "Desc 4")]}
          {:row [(number "5" 5) "" "October 12, 2022, 5:55 AM" (textwrap "The Bungalow") (textwrap "Desc 5")]}]
         (rest (#'body/prep-for-html-rendering pacific-tz {} {:cols test-columns :rows example-test-data})))))

(defn- add-rating
  "Injects `RATING-OR-COL` and `DESCRIPTION-OR-COL` into `COLUMNS-OR-ROW`"
  [columns-or-row rating-or-col description-or-col]
  (vec
   (concat (subvec columns-or-row 0 2)
           [rating-or-col]
           (subvec columns-or-row 2)
           [description-or-col])))

(def ^:private test-columns-with-remapping
  (add-rating test-columns
              {:name         "rating"
               :display_name "Rating"
               :base_type    :type/Integer
               :semantic_type :type/Category
               :remapped_to  "rating_desc"}
              {:name          "rating_desc"
               :display_name  "Rating Desc"
               :base_type     :type/Text
               :semantic_type  nil
               :remapped_from "rating"}))

(def ^:private test-data-with-remapping
  (mapv add-rating
        example-test-data
        [1 2 3]
        ["Bad" "Ok" "Good"]))

;; With a remapped column, the header should contain the name of the remapped column (not the original)1
(deftest remapped-col
  (is (= [{:row [(number "ID" "ID") (number "Latitude" "Latitude") "Rating Desc" "Last Login" "Name" "Description Column"]}
          #{6}]
         (prep-for-html-rendering' test-columns-with-remapping test-data-with-remapping))))

;; Result rows should include only the remapped column value, not the original
(deftest include-only-remapped-column-name
  (is (= [[(number "1" 1) "34.09960000° N" "Bad" "April 1, 2014, 8:30 AM" (textwrap "Stout Burgers & Beers") (textwrap "Desc 1")]
          [(number "2" 2) "34.04060000° N" "Ok" "December 5, 2014, 3:15 PM" (textwrap "The Apple Pan") (textwrap "Desc 2")]
          [(number "3" 3) "34.04740000° N" "Good" "August 1, 2014, 12:45 PM" (textwrap "The Gorbals") (textwrap "Desc 3")]]
         (map :row (rest (#'body/prep-for-html-rendering pacific-tz
                                                         {}
                                                         {:cols test-columns-with-remapping :rows test-data-with-remapping}))))))

(def ^:private header-alignment-cols
  "A remapped pair (`rating` -> `rating_desc`) followed by another column, so a shift in the headers is visible. The
  two halves have different display names so the assertions can tell which one supplied a title."
  [{:name "id"          :display_name "ID"          :base_type :type/Integer
    :visibility_type :normal :semantic_type nil}
   {:name "rating"      :display_name "Rating"      :base_type :type/Integer
    :visibility_type :normal :semantic_type :type/Category :remapped_to "rating_desc"}
   {:name "rating_desc" :display_name "Rating Desc" :base_type :type/Text
    :visibility_type :normal :semantic_type nil :remapped_from "rating"}
   {:name "title"       :display_name "Title"       :base_type :type/Text
    :visibility_type :normal :semantic_type nil}])

(def ^:private equal-display-name-cols
  "[[header-alignment-cols]] with both halves of the pair named `Rating`, as on a real instance. This is the fixture
  that reproduces the reported symptom (#71069)."
  (mapv (fn [col]
          (cond-> col
            (= "rating_desc" (:name col)) (assoc :display_name "Rating")))
        header-alignment-cols))

(def ^:private header-alignment-rows [[1 3 "Good" "Widget"]])

(def ^:private header-alignment-table-columns
  "Viz settings naming every column, in result order. Their presence masked the bug (#71069)."
  {:table.columns
   (vec (for [col-name (map :name header-alignment-cols)]
          {:name    col-name
           :enabled true}))})

(defn- rendered-table-headers
  "The titles actually rendered into the <th> cells of a `:table` part."
  ([viz-settings] (rendered-table-headers viz-settings header-alignment-cols))
  ([viz-settings cols]
   (let [data {:cols cols :rows header-alignment-rows :viz-settings viz-settings}
         part (body/render :table :inline pacific-tz {:visualization_settings {}} nil data)]
     (map last (render.tu/nodes-with-tag (:content part) :th)))))

(deftest ^:parallel remapped-column-header-alignment-test
  (testing "the header row itself drops the remapped source column and takes its name from the target"
    (is (= [(number "ID" "ID") "Rating Desc" "Title"]
           (:row (first (#'body/prep-for-html-rendering
                         pacific-tz {} {:cols header-alignment-cols
                                        :rows header-alignment-rows}))))))
  (testing "rendered <th> titles line up with that header row (#71069)"
    (is (= ["ID" "Rating Desc" "Title"]
           (rendered-table-headers {}))))
  (testing "and are the same with table-columns viz settings present (#71069)"
    (is (= ["ID" "Rating Desc" "Title"]
           (rendered-table-headers header-alignment-table-columns))))
  (testing "with both halves named alike, the reported symptom (#71069)"
    (is (= ["ID" "Rating" "Title"]
           (rendered-table-headers {} equal-display-name-cols)))))

(defn- rendered-th-titles
  "The `:title` attribute of each rendered <th>; the cell text is truncated."
  [part]
  (map (comp :title second) (render.tu/nodes-with-tag (:content part) :th)))

;; A real FK remapping and query, so the hand-written remap metadata above matches what the QP emits. Does not
;; reproduce #71069 by itself: the QP appends the remap target last, so nothing follows it to shift.
(deftest ^:synchronized remapped-column-header-alignment-e2e-test
  (mt/with-column-remappings [orders.product_id products.title]
    (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query orders {:limit 1})}]
      (testing "a real remapped FK column renders its remapped title, currency suffix intact (#71069)"
        (let [data (:data (:result (notification.execute/execute-card (mt/user->id :crowberto)
                                                                      (:id card))))
              part (body/render :table :inline pacific-tz card nil data)]
          ;; "Product ID [external remap]" is the Dimension name `with-column-remappings` creates
          (is (= ["ID" "User ID" "Product ID [external remap]" "Subtotal" "Tax" "Total"
                  "Discount ($)" "Created At" "Quantity"]
                 (rendered-th-titles part))))))))

;; There should be no truncation warning if the number of rows/cols is fewer than the row/column limit
(deftest no-truncation-warnig
  (is (= ""
         (html (#'body/render-truncation-warning 100 10)))))

;; When there are more rows than the limit, check to ensure a truncation warning is present
(deftest truncation-warning-when-rows-exceed-max
  (is (true?
       (let [html-output (html (#'body/render-truncation-warning 10 100))]
         (boolean (re-find #"Showing.*10.*of.*100.*rows" html-output))))))

(def ^:private test-columns-with-date-semantic-type
  (update test-columns 2 merge {:base_type    :type/Text
                                :effective_type :type/DateTime
                                :coercion_strategy :Coercion/ISO8601->DateTime}))

(deftest cols-with-semantic-types
  (is (= [{:row [(number "1" 1) "34.09960000° N" "April 1, 2014, 8:30 AM" (textwrap "Stout Burgers & Beers") (textwrap "Desc 1")]}
          {:row [(number "2" 2) "34.04060000° N" "December 5, 2014, 3:15 PM" (textwrap "The Apple Pan") (textwrap "Desc 2")]}
          {:row [(number "3" 3) "34.04740000° N" "August 1, 2014, 12:45 PM" (textwrap "The Gorbals") (textwrap "Desc 3")]}
          {:row [(number "4" 4) "0.00000000° N" "September 1, 2018, 7:32 PM" (textwrap "The Tipsy Tardigrade") (textwrap "Desc 4")]}
          {:row [(number "5" 5) "" "October 12, 2022, 5:55 AM" (textwrap "The Bungalow") (textwrap "Desc 5")]}]
         (rest (#'body/prep-for-html-rendering pacific-tz
                                               {}
                                               {:cols test-columns-with-date-semantic-type :rows example-test-data})))))

(deftest error-test
  (testing "renders error"
    (is (= "An error occurred while displaying this card."
           (-> (body/render :render-error nil nil nil nil nil) :content last str))))
  (testing "renders card error"
    (is (= "There was a problem with this question."
           (-> (body/render :card-error nil nil nil nil nil) :content last)))))

(defn- render-scalar-value [results]
  (-> (body/render :scalar nil pacific-tz nil nil results)
      :content
      last))

(deftest ^:parallel scalar-test
  (testing "renders int"
    (is (= "10"
           (render-scalar-value {:cols [{:name         "ID",
                                         :display_name "ID",
                                         :base_type    :type/BigInteger
                                         :semantic_type nil}]
                                 :rows [[10]]})))))

(deftest ^:parallel scalar-test-2
  (testing "renders float"
    (is (= "10.12"
           (render-scalar-value {:cols [{:name         "floatnum",
                                         :display_name "FLOATNUM",
                                         :base_type    :type/Float
                                         :semantic_type nil}]
                                 :rows [[10.12345]]})))))

(deftest ^:parallel scalar-test-3
  (testing "renders string"
    (is (= "foo"
           (render-scalar-value {:cols [{:name         "stringvalue",
                                         :display_name "STRINGVALUE",
                                         :base_type    :type/Text
                                         :semantic_type nil}]
                                 :rows [["foo"]]})))))

(deftest ^:parallel scalar-test-4
  (testing "renders date"
    (is (= "April 1, 2014, 8:30 AM"
           (render-scalar-value {:cols [{:name         "date",
                                         :display_name "DATE",
                                         :base_type    :type/DateTime
                                         :semantic_type nil}]
                                 :rows [["2014-04-01T08:30:00.0000"]]})))))

(defn- scalar-style [results]
  (-> (body/render :scalar nil pacific-tz nil nil results)
      :content
      second
      :style))

(def ^:private segment-color "#84BB4C")

(defn- scalar-results
  ([segments] (scalar-results segments 42))
  ([segments value]
   {:cols         [{:name "count" :display_name "Count" :base_type :type/Integer}
                   {:name "target" :display_name "Target" :base_type :type/Integer}]
    :rows         [[value 80]]
    :viz-settings {:scalar.segments segments}}))

(deftest ^:parallel scalar-segment-color-test
  (testing "the value takes the color of the first segment whose range contains it"
    (are [segments] (str/includes? (scalar-style (scalar-results segments)) segment-color)
      [{:min 0 :max 100 :color segment-color}]
      [{:min 0 :max 10 :color "#FF0000"} {:min 10 :max 100 :color segment-color}]
      [{:min 40 :color segment-color}]
      [{:max 50 :color segment-color}]
      [{:min nil :max 50 :color segment-color}]))
  (testing "a bound naming another column of the same result resolves to that column's value"
    (are [segments] (str/includes? (scalar-style (scalar-results segments)) segment-color)
      [{:min 0 :max "target" :color segment-color}]
      [{:min "count" :max "target" :color segment-color}])
    (is (not (str/includes? (scalar-style (scalar-results [{:min "target" :color segment-color}])) segment-color))))
  (testing "no matching segment falls back to the default color"
    (are [segments] (not (str/includes? (scalar-style (scalar-results segments)) segment-color))
      nil
      []
      [{:min 0 :max 10 :color segment-color}]
      [{:min 50 :color segment-color}]
      [{:min nil :max nil :color segment-color}]))
  (testing "a matching segment without a color gets the same fallback as in the app"
    (are [segments] (str/includes? (scalar-style (scalar-results segments)) style/color-text-secondary)
      [{:min 0 :max 100}]
      [{:min 0 :max 100 :color nil}]
      [{:min 0 :max 100} {:min 0 :max 100 :color segment-color}]))
  (testing "a numeric string is colored by its number, like in the app"
    (is (str/includes? (scalar-style (scalar-results [{:min 0 :max 100 :color segment-color}] "42")) segment-color))
    (is (not (str/includes? (scalar-style (scalar-results [{:min 0 :max 10 :color segment-color}] "42")) segment-color))))
  (testing "a non-numeric value is never colored (#82820)"
    (are [value] (not (str/includes? (scalar-style (scalar-results [{:min 0 :color segment-color}] value)) segment-color))
      "foo"
      "42%"
      ""
      nil))
  (testing "a bound that can't resolve counts as unset, leaving the range open-ended on that side"
    (are [segments] (str/includes? (scalar-style (scalar-results segments)) segment-color)
      [{:min 0 :max "nope" :color segment-color}]
      [{:min 0 :max {:id 1 :type "card" :column "count"} :color segment-color}])
    (is (str/includes? (scalar-style (assoc (scalar-results [{:min 0 :max "target" :color segment-color}])
                                            :rows [[42 nil]]))
                       segment-color)))
  (testing "a segment left with no bounds colors nothing"
    (are [results] (not (str/includes? (scalar-style results) segment-color))
      (scalar-results [{:min "nope" :color segment-color}])
      (scalar-results [{:min "count" :color segment-color}] nil)
      (assoc (scalar-results [{:min "count" :color segment-color}]) :rows []))))

(deftest ^:parallel scalar-test-5
  (testing "Includes raw text"
    (testing "for scalars"
      (let [results {:cols [{:name         "stringvalue",
                             :display_name "STRINGVALUE",
                             :base_type    :type/Text
                             :semantic_type nil}]
                     :rows [["foo"]]}]
        (is (= "foo"
               (:render/text (body/render :scalar nil pacific-tz nil nil results))))
        (is (=? {:attachments nil
                 :content     [:div
                               {:style string?}
                               "foo"]
                 :render/text "foo"}
                (body/render :scalar nil pacific-tz nil nil results)))))
    (testing "for smartscalars"
      (let [cols    [{:name         "value",
                      :display_name "VALUE",
                      :base_type    :type/Decimal}
                     {:name           "time",
                      :display_name   "TIME",
                      :base_type      :type/DateTime
                      :effective_type :type/DateTime}]
            results {:cols cols
                     :rows [[40.0 :this-month]
                            [30.0 :last-month]
                            [20.0 :month-before]]
                     :insights [{:previous-value 30.0
                                 :unit :month
                                 :last-change 1.333333
                                 :col "value"
                                 :last-value 40.0}]}
            sameres {:cols cols
                     :rows [[40.0 :this-month]
                            [40.0 :last-month]
                            [40.0 :month-before]]
                     :insights [{:previous-value 40.0
                                 :unit :month
                                 :last-change 1.0
                                 :col "value"
                                 :last-value 40.0}]}
            ;; by "dumb" it is meant "without nonnil insights"
            dumbres {:cols cols
                     :rows [[20.0 :month-before]]
                     :insights [{:previous-value nil
                                 :unit nil
                                 :last-change nil
                                 :col "value"
                                 :last-value 20.0}]}]
        (is (= "40\nUp 133.33% vs. previous month: 30"
               (:render/text (body/render :smartscalar nil pacific-tz nil nil results))))
        (is (= "40\nNo change vs. previous month: 40"
               (:render/text (body/render :smartscalar nil pacific-tz nil nil sameres))))
        (is (= "20\nNothing to compare to."
               (:render/text (body/render :smartscalar nil pacific-tz nil nil dumbres))))
        (is (=? {:attachments nil
                 :content     vector?
                 :render/text "40\nUp 133.33% vs. previous month: 30"}
                (body/render :smartscalar nil pacific-tz nil nil results)))))))

(def ^:private object-card
  {:name "T" :display :object})

(def ^:private object-id-col
  {:name "id" :display_name "ID" :base_type :type/BigInteger :semantic_type :type/PK})

(defn- render-object-html [data]
  (html (:content (body/render :object nil pacific-tz object-card nil data))))

(deftest ^:parallel object-detail-test
  (let [data     {:cols [object-id-col
                         {:name "name" :display_name "Name" :base_type :type/Text}
                         {:name "created" :display_name "Created" :base_type :type/DateTime}]
                  :rows [[1 "Widget" "2014-04-01T08:30:00.0000"]
                         [2 "Gadget" "2015-01-01T00:00:00.0000"]]}
        html-str (render-object-html data)]
    (testing "renders each column as a label/value pair for the first row, with per-column formatting"
      (is (str/includes? html-str "Name"))
      (is (str/includes? html-str "Widget"))
      (is (str/includes? html-str "April 1, 2014, 8:30 AM")))
    (testing "only the first row is rendered (a static email can't paginate)"
      (is (not (str/includes? html-str "Gadget"))))
    (testing "notes when more records exist"
      (is (str/includes? html-str "Showing 1 of 2 records")))))

(deftest ^:parallel object-detail-single-row-test
  (testing "a single row shows no 'more records' note"
    (let [data {:cols [{:name "id" :display_name "ID" :base_type :type/Text}]
                :rows [["only"]]}]
      (is (not (str/includes? (render-object-html data) "Showing 1 of"))))))

(deftest ^:parallel object-detail-details-only-columns-test
  (testing "details-only columns (hidden in tables) ARE shown in object detail"
    (let [data {:cols [object-id-col
                       {:name "notes" :display_name "Notes" :base_type :type/Text :visibility_type :details-only}]
                :rows [[1 "internal note"]]}
          html-str (render-object-html data)]
      (is (str/includes? html-str "Notes"))
      (is (str/includes? html-str "internal note")))))

(deftest ^:parallel object-detail-hidden-columns-test
  (testing "sensitive columns are dropped"
    (let [data {:cols [object-id-col
                       {:name "ssn" :display_name "SSN" :base_type :type/Text :visibility_type :sensitive}]
                :rows [[1 "999-99-9999"]]}
          html-str (render-object-html data)]
      (is (not (str/includes? html-str "999-99-9999")))
      (is (not (str/includes? html-str "SSN"))))))

(deftest ^:parallel object-detail-empty-values-test
  (testing "missing values (nil or blank) render as a muted 'Empty' placeholder, like the live viz"
    (let [data     {:cols [object-id-col
                           {:name "name" :display_name "Name" :base_type :type/Text}
                           {:name "note" :display_name "Note" :base_type :type/Text}]
                    :rows [[1 nil "   "]]}
          html-str (render-object-html data)
          empties  (count (re-seq #"Empty" html-str))]
      (testing "both the nil and the blank-string values are shown as Empty"
        (is (= 2 empties)))
      (testing "the placeholder is styled in the secondary/muted color, not left blank"
        (is (str/includes? html-str style/color-gray-3))))))

(defn render-truncation-warning' [row-limit row-count]
  (match/replace-all (#'body/render-truncation-warning row-limit row-count)
    {:style _} :style-map))

(deftest no-truncation-warnig-for-style
  (is (nil? (render-truncation-warning' 10 5))))

(deftest renders-truncation
  (is (= [:div
          :style-map
          [:div :style-map "Showing "
           [:strong :style-map "20"] " of " [:strong :style-map "21"] " rows."]]
         (render-truncation-warning' 20 21))))

(deftest ^:synchronized table-truncation-warning-names-the-drawn-row-count-test
  (testing "the \"Showing N of M rows\" notice names as many rows as the table draws (#82070)"
    (let [data      {:cols [{:name "n" :display_name "N" :base_type :type/Integer}]
                     :rows (mapv vector (range 150))}
          rendered  (fn []
                      (html (:content (body/render :table :inline pacific-tz {:visualization_settings {}} nil data))))
          body-rows (fn [html-str] (dec (count (re-seq #"<tr" html-str))))]
      (testing "with the limit at its default, 20 rows are drawn and the notice says 20"
        (let [html-str (rendered)]
          (is (= 20 (body-rows html-str)))
          (is (re-find #"Showing .*>20<.* of .*>150<.* rows" html-str))))
      (testing "with the limit set above the 100-row cap, 100 rows are drawn and the notice says 100"
        (mt/with-temporary-setting-values [attachment-table-row-limit 500]
          (let [html-str (rendered)]
            (is (= 100 (body-rows html-str)))
            (is (re-find #"Showing .*>100<.* of .*>150<.* rows" html-str))))))))

;; Test rendering a bar graph
;;
;; These test render the bar graph to ensure no exceptions are thrown, then look at the flattened HTML data structures
;; to see if the column names for the columns we're graphing are present in the result

(defn- flatten-html-data
  "Takes the tree-based Clojure HTML data structure and flattens it to a seq"
  [html-data]
  (tree-seq coll? seq html-data))

(def ^:private default-columns
  [{:name         "Price",
    :display_name "Price",
    :base_type    :type/BigInteger
    :semantic_type nil}
   {:name         "NumPurchased",
    :display_name "NumPurchased",
    :base_type    :type/BigInteger
    :semantic_type nil}])

(def ^:private default-multi-columns
  [{:name         "Price",
    :display_name "Price",
    :base_type    :type/BigInteger
    :semantic_type nil}
   {:name         "NumPurchased",
    :display_name "NumPurchased",
    :base_type    :type/BigInteger
    :semantic_type nil}
   {:name         "NumKazoos",
    :display_name "NumKazoos",
    :base_type    :type/BigInteger
    :semantic_type nil}
   {:name         "ExtraneousColumn",
    :display_name "ExtraneousColumn",
    :base_type    :type/BigInteger
    :semantic_type nil}])

(defn has-inline-image? [rendered]
  (some #{:img} (flatten-html-data rendered)))

(defn- render-funnel [results]
  (body/render :funnel :inline pacific-tz render.tu/test-card nil results))

(deftest render-funnel-test
  (testing "Test that we can render a funnel with all valid values"
    (is (has-inline-image?
         (render-funnel
          {:cols         default-columns
           :rows         [[10.0 1] [5.0 10] [2.50 20] [1.25 30]]
           :viz-settings {}})))))

(deftest render-funnel-test-2
  (testing "Test that we can render a funnel with extraneous columns and also weird strings stuck in places"
    (is (has-inline-image?
         (render-funnel
          {:cols         default-multi-columns
           :rows         [[10.0 1 2 2] [5.0 10 "11.1" 1] ["2.50" 20 1337 0] [1.25 30 -2 "-2"]]
           :viz-settings {}})))))

(deftest render-funnel-test-3
  (testing "Test that we can have some nil values stuck everywhere"
    (is (has-inline-image?
         (render-funnel
          {:cols         default-columns
           :rows         [[nil 1] [11.0 nil] [nil nil] [2.50 20] [1.25 30]]
           :viz-settings {}})))))

(deftest render-funnel-visualizer
  (testing "Visualizer funnel charts render"
    (let [test-card-1 {:id 192 :entity_id "abc" :name "SCALAR 3"}
          test-card-2 {:id 191 :entity_id "def" :name "SCALAR 2"}
          test-card-3 {:id 190 :entity_id "ghi" :name "SCALAR 1"}
          test-dashcard {:series-results
                         [{:result {:data {:rows [[420]] :cols [{:name "count"}]}}
                           :card test-card-2}
                          {:result {:data {:rows [[2495]] :cols [{:name "count"}]}}
                           :card test-card-3}]
                         :visualization_settings
                         {:visualization
                          {:display "funnel",
                           :columns
                           [{:name "COLUMN_1",
                             :display_name "Count"}
                            {:name "DIMENSION",
                             :display_name "DIMENSION"}],
                           :columnValuesMapping
                           {:COLUMN_1
                            [{:sourceId "card:192", :originalName "count", :name "COLUMN_1"}
                             {:sourceId "card:191", :originalName "count", :name "COLUMN_2"}
                             {:sourceId "card:190", :originalName "count", :name "COLUMN_3"}],
                            :DIMENSION
                            ["$_card:192_name" "$_card:191_name" "$_card:190_name"]},
                           :settings
                           {:card.title "My new visualization",
                            :funnel.metric "COLUMN_1",
                            :funnel.dimension "DIMENSION",
                            :funnel.order_dimension "DIMENSION",
                            :funnel.rows
                            [{:key "SCALAR 1" :name "SCALAR 1" :enabled true}
                             {:key "SCALAR 2" :name "SCALAR 2" :enabled true}
                             {:key "SCALAR 3" :name "SCALAR 3" :enabled true}]}}}}
          test-data {:rows [[168]]
                     :cols [{:name "count" :display_name "Count"}]}]
      (is (has-inline-image?
           (body/render :funnel :inline pacific-tz test-card-1 test-dashcard test-data))))))

(defn- render-error?
  [pulse-body]
  (let [content (get-in pulse-body [0 :content 0 :content])]
    (str/includes? content "error occurred")))

(deftest render-funnel-text-row-labels-test
  (testing "Static-viz Funnel Chart with text keys in viz-settings renders without error (#26944)."
    (mt/dataset test-data
      (let [funnel-query (mt/mbql-query orders
                           {:aggregation [[:count]]
                            :breakout    [!month-of-year.created_at]})
            funnel-card  {:display       :funnel
                          :dataset_query funnel-query
                          :visualization_settings
                          {:funnel.rows
                           [{:key "December", :name "December", :enabled true}
                            {:key "November", :name "November", :enabled true}
                            {:key "October", :name "October", :enabled true}
                            {:key "September", :name "September", :enabled true}
                            {:key "August", :name "August", :enabled true}
                            {:key "July", :name "July", :enabled true}
                            {:key "June", :name "June", :enabled true}
                            {:key "May", :name "May", :enabled true}
                            {:key "April", :name "April", :enabled true}
                            {:key "March", :name "March", :enabled true}
                            {:key "February", :name "February", :enabled true}
                            {:key "January", :name "January", :enabled true}],
                           :funnel.order_dimension "CREATED_AT"}}]
        (mt/with-temp [:model/Card {card-id :id} funnel-card]
          (let [doc        (render.tu/render-card-as-hickory! card-id)
                pulse-body (hik.s/select
                            (hik.s/class "pulse-body")
                            doc)]
            (is (not (render-error? pulse-body)))))))))

(deftest render-gauge-with-dynamic-goals-test
  (testing "Static-viz Gauge resolves a bound naming another column of the same query and fills a legacy colorless
            segment with a default color instead of failing"
    (mt/dataset test-data
      (mt/with-temp [:model/Card {card-id :id} {:display                :gauge
                                                :dataset_query          (mt/mbql-query venues
                                                                          {:aggregation [[:count] [:sum $price]]})
                                                :visualization_settings {:gauge.segments
                                                                         [{:min 0 :max "sum" :color "#84BB4C"}
                                                                          {:min 0 :max "count"}]}}]
        (let [doc        (render.tu/render-card-as-hickory! card-id)
              pulse-body (hik.s/select (hik.s/class "pulse-body") doc)
              arc-paths  (hik.s/select (hik.s/descendant (hik.s/class "visx-pie-arcs-group") (hik.s/tag :path))
                                       doc)
              arc-fills  (->> arc-paths
                              (map (comp :fill :attrs))
                              ;; the first arc is the full-range background arc
                              rest)]
          (is (not (render-error? pulse-body)))
          (is (= 2 (count arc-fills)))
          (is (some #{"#84BB4C"} arc-fills))
          (is (every? #(re-matches #"#[0-9A-Fa-f]{6}" %) arc-fills)
              "the colorless segment gets a resolved hex fill"))))))

(deftest render-scalar-with-self-column-segment-test
  (testing "Static-viz Scalar colors its value by a segment whose bound names another column of the same query"
    (mt/dataset test-data
      (mt/with-temp [:model/Card {card-id :id} {:display                :scalar
                                                :dataset_query          (mt/mbql-query venues
                                                                          {:aggregation [[:count] [:sum $price]]})
                                                :visualization_settings {:scalar.field    "count"
                                                                         :scalar.segments [{:min 0 :max "sum" :color "#84BB4C"}]}}]
        (let [doc        (render.tu/render-card-as-hickory! card-id)
              pulse-body (hik.s/select (hik.s/class "pulse-body") doc)
              colored    (hik.s/select (hik.s/attr :style #(str/includes? % "#84BB4C")) doc)]
          (is (not (render-error? pulse-body)))
          (is (= ["100"] (mapcat :content colored))))))))

(deftest render-scalar-with-referenced-segment-test
  (testing "Static-viz Scalar colors its value by a segment whose bound is another card's value"
    ;; venues count is 100, checkins count is 1000: the value is below the goal, so only the `:max` segment may match
    (mt/with-temp [:model/Card {goal-id :id} {:dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}
                   :model/Card card          {:display                :scalar
                                              :dataset_query          (mt/mbql-query venues {:aggregation [[:count]]})
                                              :visualization_settings {:scalar.segments
                                                                       [{:min   {:id goal-id :type "card" :column "count"}
                                                                         :color "#FF0000"}
                                                                        {:max   {:id goal-id :type "card" :column "count"}
                                                                         :color "#84BB4C"}]}}]
      (let [{:keys [result goal-values]} (notification.execute/execute-card (mt/user->id :crowberto) (:id card))
            content (html (:content (channel.render/render-pulse-card :inline "UTC" card nil result
                                                                      {:channel.render/goal-values goal-values})))]
        (is (= 1000 (get-in goal-values ["card" (str goal-id) :data :rows 0 0])))
        (is (str/includes? content "#84BB4C"))
        (is (not (str/includes? content "#FF0000")))))))

(def ^:private funnel-rows
  [["cart" 1500]
   ["checkout" 450]
   ["homepage" 10000]
   ["product_page" 5000]
   ["purchase" 225]])

(tx/defdataset funnel-data
  [["stages"
    [{:field-name "stage", :base-type :type/Text}
     {:field-name "count", :base-type :type/Quantity}]
    funnel-rows]])

(deftest render-funnel-with-row-keys-test
  (testing "Static-viz Funnel Chart with text keys in viz-settings and text in returned
            rows renders without error and in the order specified by the viz-settings (#39743)."
    (mt/dataset funnel-data
      (let [funnel-query {:database (mt/id)
                          :type     :query
                          :query
                          {:source-table (mt/id :stages)
                           ;; we explicitly select the 2 columns because if we don't the query returns the ID as well.
                           ;; this is done here to construct the failing case resulting from the reproduction steps in issue #39743
                           :fields       [[:field (mt/id :stages :stage)]
                                          [:field (mt/id :stages :count)]]}}
            funnel-card  {:display       :funnel
                          :dataset_query funnel-query
                          :visualization_settings
                          {:funnel.rows
                           [{:key "homepage" :name "homepage" :enabled true}
                            {:key "product_page" :name "product_page" :enabled true}
                            {:key "cart" :name "cart" :enabled true}
                            {:key "checkout" :name "checkout" :enabled true}
                            {:key "purchase" :name "purchase" :enabled true}]}}]
        (mt/with-temp [:model/Card {card-id :id} funnel-card]
          (let [row-names      (into #{} (map first funnel-rows))
                doc            (render.tu/render-card-as-hickory! card-id)
                section-labels (->> doc
                                    (hik.s/select (hik.s/tag :tspan))
                                    (mapv (comp first :content))
                                    (filter row-names))]
            (is (= (map :key (get-in funnel-card [:visualization_settings :funnel.rows]))
                   section-labels))))))))

(deftest render-funnel-with-null-step-test
  (testing "Static-viz Funnel Chart shows a null step as (empty) with its value, like the interactive funnel (#45261)"
    (let [query (lib/native-query (mt/metadata-provider)
                                  (str "select 'foo' as step, 10 as v"
                                       " union all select 'baz', 8"
                                       " union all select null, 6"
                                       " union all select 'bar', 4"))
          steps #{"foo" "baz" "(empty)" "bar"}]
      (doseq [[desc viz-settings expected-steps]
              [["in the order of the query's rows"
                {}
                ["foo" "baz" "(empty)" "bar"]]
               ["in the order of saved funnel.rows"
                {:funnel.rows [{:key "foo" :name "foo" :enabled true}
                               {:key "(empty)" :name "(empty)" :enabled true}
                               {:key "baz" :name "baz" :enabled true}
                               {:key "bar" :name "bar" :enabled true}]}
                ["foo" "(empty)" "baz" "bar"]]
               ["after the steps of saved funnel.rows that lack it"
                {:funnel.rows [{:key "foo" :name "foo" :enabled true}
                               {:key "baz" :name "baz" :enabled true}
                               {:key "bar" :name "bar" :enabled true}]}
                ["foo" "baz" "bar" "(empty)"]]]]
        (testing desc
          (mt/with-temp [:model/Card {card-id :id} {:display                :funnel
                                                    :dataset_query          query
                                                    :visualization_settings viz-settings}]
            (let [texts (->> (render.tu/render-card-as-hickory! card-id)
                             (hik.s/select (hik.s/tag :tspan))
                             (mapv (comp first :content)))]
              (is (= expected-steps (filter steps texts)))
              (is (some #{"60.00 %"} texts)))))))))

(deftest render-funnel-with-numeric-steps-in-saved-order-test
  (testing "Static-viz Funnel Chart matches steps to the keys of saved funnel.rows by value and type, like the interactive funnel"
    (doseq [[desc sql saved-steps expected-texts]
            [["in a saved order that differs from the query's rows"
              "select 1 as step, 10 as v union all select 2, 8 union all select 3, 4"
              [[3 true] [1 true] [2 true]]
              ["3" "4" "STEP" "1" "250.00 %" "10" "2" "200.00 %" "8"]]
             ["leaving out a hidden step"
              "select 1 as step, 10 as v union all select 2, 8 union all select 3, 4"
              [[1 true] [2 false] [3 true]]
              ["1" "10" "STEP" "3" "40.00 %" "4"]]
             ["with a step that saved funnel.rows lack last"
              "select 1 as step, 10 as v union all select 2, 8 union all select 3, 4"
              [[2 true] [1 true]]
              ["2" "8" "STEP" "1" "125.00 %" "10" "3" "50.00 %" "4"]]
             ["with a null step saved as (empty)"
              "select 1 as step, 10 as v union all select 2, 8 union all select null, 6 union all select 3, 4"
              [["(empty)" true] [3 true] [1 true] [2 true]]
              ["(empty)" "6" "STEP" "3" "66.67 %" "4" "1" "166.67 %" "10" "2" "133.33 %" "8"]]
             ["with boolean steps and a null step"
              "select false as step, 6 as v union all select true, 10 union all select null, 3"
              [[false true] [true true] ["(empty)" true]]
              ["false" "6" "STEP" "true" "166.67 %" "10" "(empty)" "50.00 %" "3"]]
             ["with boolean steps in a saved order that differs from the query's rows"
              "select true as step, 10 as v union all select false, 6"
              [[false true] [true true]]
              ["false" "6" "STEP" "true" "166.67 %" "10"]]
             ["keeping the query's order for text steps whose saved keys are numbers"
              "select '1' as step, 10 as v union all select '2', 8 union all select '3', 4"
              [[3 true] [1 true] [2 true]]
              ["1" "10" "STEP" "2" "80.00 %" "8" "3" "40.00 %" "4"]]
             ["keeping the query's order for boolean steps whose saved keys are their text"
              "select true as step, 10 as v union all select false, 6"
              [["false" true] ["true" true]]
              ["true" "10" "STEP" "false" "60.00 %" "6"]]
             ["keeping the query's order for boolean steps after a null step, whose saved keys are their text"
              "select null as step, 3 as v union all select true, 10 union all select false, 6"
              [["false" true] ["null" true] ["true" true]]
              ["(empty)" "3" "STEP" "true" "333.33 %" "10" "false" "200.00 %" "6"]]]]
      (testing desc
        (mt/with-temp [:model/Card {card-id :id} {:display                :funnel
                                                  :dataset_query          (lib/native-query (mt/metadata-provider) sql)
                                                  :visualization_settings
                                                  {:funnel.rows (for [[k enabled?] saved-steps]
                                                                  {:key k :name k :enabled enabled?})}}]
          (is (= expected-texts
                 (->> (render.tu/render-card-as-hickory! card-id)
                      (hik.s/select (hik.s/tag :tspan))
                      (mapv (comp first :content))))))))))

(deftest render-funnel-leaves-out-false-values-test
  (testing "Static-viz Funnel Chart leaves out a step whose value is false"
    (mt/with-temp [:model/Card {card-id :id} {:display       :funnel
                                              :dataset_query (lib/native-query
                                                              (mt/metadata-provider)
                                                              (str "select 'a' as step, true as v"
                                                                   " union all select 'b', false"
                                                                   " union all select 'c', true"))}]
      (is (= ["a" "1" "STEP" "c" "100 %" "1"]
             (->> (render.tu/render-card-as-hickory! card-id)
                  (hik.s/select (hik.s/tag :tspan))
                  (mapv (comp first :content))))))))

;; Test data with numeric first column and text second column
;; This matches the bug scenario: SELECT 100 as val, 'step 1' as step
(def ^:private funnel-numeric-first-rows
  [[100 "homepage"]
   [50 "cart"]
   [25 "checkout"]
   [10 "purchase"]])

(tx/defdataset funnel-numeric-first-data
  [["stages"
    [{:field-name "val", :base-type :type/Integer}
     {:field-name "step", :base-type :type/Text}]
    funnel-numeric-first-rows]])

(deftest render-funnel-with-numeric-first-column-test
  (testing "Static-viz Funnel Chart auto-detects dimension/metric when metric column is first (#28568)"
    (mt/dataset funnel-numeric-first-data
      (let [funnel-query {:database (mt/id)
                          :type     :query
                          :query
                          {:source-table (mt/id :stages)
                           :fields       [[:field (mt/id :stages :val)]
                                          [:field (mt/id :stages :step)]]}}
            funnel-card  {:display       :funnel
                          :dataset_query funnel-query
                          :visualization_settings {}}]
        (mt/with-temp [:model/Card {card-id :id} funnel-card]
          (let [row-names  (into #{} (map second funnel-numeric-first-rows))
                doc        (render.tu/render-card-as-hickory! card-id)
                pulse-body (hik.s/select (hik.s/class "pulse-body") doc)
                labels     (->> doc
                                (hik.s/select (hik.s/tag :tspan))
                                (mapv (comp first :content))
                                (filter row-names))]
            (is (not (render-error? pulse-body)))
            (is (seq labels) "Dimension labels (step names) should appear in the rendered funnel"))))))
  (testing "Explicit funnel.dimension setting is honored even when metric is first"
    (mt/dataset funnel-numeric-first-data
      (let [funnel-query {:database (mt/id)
                          :type     :query
                          :query
                          {:source-table (mt/id :stages)
                           :fields       [[:field (mt/id :stages :val)]
                                          [:field (mt/id :stages :step)]]}}
            funnel-card  {:display       :funnel
                          :dataset_query funnel-query
                          :visualization_settings {:funnel.dimension "STEP"}}]
        (mt/with-temp [:model/Card {card-id :id} funnel-card]
          (let [row-names  (into #{} (map second funnel-numeric-first-rows))
                doc        (render.tu/render-card-as-hickory! card-id)
                pulse-body (hik.s/select (hik.s/class "pulse-body") doc)
                labels     (->> doc
                                (hik.s/select (hik.s/tag :tspan))
                                (mapv (comp first :content))
                                (filter row-names))]
            (is (not (render-error? pulse-body)))
            (is (seq labels) "Dimension labels should appear when funnel.dimension is set")))))))

;; Test data with 3 columns where dimension is at index 2
;; This matches the bug scenario: SELECT 'foo' as col, 100 as val, 'step 1' as step
(def ^:private funnel-three-col-rows
  [["foo" 100 "homepage"]
   ["bar" 50  "cart"]
   ["baz" 25  "checkout"]
   ["qux" 10  "purchase"]])

(tx/defdataset funnel-three-col-data
  [["stages"
    [{:field-name "col", :base-type :type/Text}
     {:field-name "val", :base-type :type/Integer}
     {:field-name "step", :base-type :type/Text}]
    funnel-three-col-rows]])

(deftest render-funnel-with-three-columns-explicit-settings-test
  (testing "Static-viz Funnel Chart works when dimension is at index 2 with explicit funnel.dimension and funnel.metric"
    (mt/dataset funnel-three-col-data
      (let [funnel-query {:database (mt/id)
                          :type     :query
                          :query
                          {:source-table (mt/id :stages)
                           :fields       [[:field (mt/id :stages :col)]
                                          [:field (mt/id :stages :val)]
                                          [:field (mt/id :stages :step)]]}}
            funnel-card  {:display       :funnel
                          :dataset_query funnel-query
                          :visualization_settings {:funnel.dimension "STEP"
                                                   :funnel.metric    "VAL"}}]
        (mt/with-temp [:model/Card {card-id :id} funnel-card]
          (let [row-names  (into #{} (map #(nth % 2) funnel-three-col-rows))
                doc        (render.tu/render-card-as-hickory! card-id)
                pulse-body (hik.s/select (hik.s/class "pulse-body") doc)
                labels     (->> doc
                                (hik.s/select (hik.s/tag :tspan))
                                (mapv (comp first :content))
                                (filter row-names))]
            (is (not (render-error? pulse-body))
                "3-column funnel with explicit dimension/metric should not error")
            (is (seq labels)
                "Dimension labels (step names) should appear in the rendered funnel")))))))

(deftest render-pie-chart-test
  (testing "The static-viz pie chart renders correctly."
    (mt/dataset test-data
      (let [q       (mt/mbql-query products
                      {:aggregation [[:count]]
                       :breakout    [$category]})
            colours {:Doohickey "#AAAAAA"
                     :Gadget    "#BBBBBB"
                     :Gizmo     "#CCCCCC"
                     :Widget    "#DDDDDD"}]
        (mt/with-temp [:model/Card {card-a-id :id} {:name                   "not-a-crumble"
                                                    :display                :pie
                                                    :visualization_settings {:pie.colors colours}
                                                    :dataset_query          q}
                       :model/Card {card-b-id :id} {:name                   "maybe-a-donut"
                                                    :display                :pie
                                                    :visualization_settings {:pie.show_legend false
                                                                             :pie.show_total  false
                                                                             :pie.colors      colours}
                                                    :dataset_query          q}]
          (let [card-a-doc (render.tu/render-card-as-hickory! card-a-id)
                card-b-doc (render.tu/render-card-as-hickory! card-b-id)]
            ;; The test asserts that all 4 slices exist by seeing that each path element has the colour assigned to that category
            ;; we should expect to see each of the 4 (and only those 4) colours.
            ;; This is also true of the colours for the legend marker elements.
            ;; When legend and Totals are disabled, we should expect those elements not to exist in the render
            (doseq [[doc test-str expectations] [[card-a-doc "Renders with legend and 'total'."
                                                  {:legend-els-colours #{"#AAAAAA" "#BBBBBB" "#CCCCCC" "#DDDDDD"}
                                                   :slice-els-colours  #{"#AAAAAA" "#BBBBBB" "#CCCCCC" "#DDDDDD"}
                                                   :total-els-text     #{"Total"}}]
                                                 [card-b-doc "Renders legend even if disabled in viz-settings, so that static pie charts are legible, but does not render total if it is disabled."
                                                  {:legend-els-colours #{"#AAAAAA" "#BBBBBB" "#CCCCCC" "#DDDDDD"}
                                                   :slice-els-colours  #{"#AAAAAA" "#BBBBBB" "#CCCCCC" "#DDDDDD"}
                                                   :total-els-text     #{}}]]]
              (let [legend-elements (->> (hik.s/select (hik.s/child (hik.s/class "visx-group") (hik.s/tag :rect)) doc)
                                         (map #(get-in % [:attrs :fill]))
                                         set)
                    slice-elements  (->> (hik.s/select (hik.s/tag :path) doc)
                                         (map #(get-in % [:attrs :fill]))
                                         set)
                    total-elements  (->> (hik.s/select (hik.s/find-in-text #"Total") doc)
                                         (map (fn [el] (-> el :content first)))
                                         set)]
                (testing test-str
                  (is (= expectations
                         {:legend-els-colours legend-elements
                          :slice-els-colours  slice-elements
                          :total-els-text     total-elements})))))))))))

(deftest ^:parallel format-percentage-test
  (are [value expected] (= expected
                           (body/format-percentage 12345.4321 value))
    ".," "1,234,543.21%"
    "^&" "1&234&543^21%"
    " "  "1,234,543 21%"
    nil  "1,234,543.21%"
    ""   "1,234,543.21%"))

(deftest add-dashcard-timeline-events-test-34924
  (testing "Timeline events should be added to the isomorphic renderer stages"
    (mt/dataset test-data
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Collection {collection-id :id :as _collection} {:name "Rasta's Collection"}
                       :model/Timeline tl-a {:name "tl-a" :collection_id collection-id}
                       :model/Timeline tl-b {:name "tl-b" :collection_id collection-id}
                       :model/TimelineEvent _ {:timeline_id (u/the-id tl-a) :name "un-1"}
                       :model/TimelineEvent _ {:timeline_id (u/the-id tl-a) :name "archived-1"}
                       :model/TimelineEvent _ {:timeline_id (u/the-id tl-b) :name "un-2"}
                       :model/TimelineEvent _ {:timeline_id (u/the-id tl-b) :name "archived-2"}
                       :model/Card {dataset-query :dataset_query
                                    :as           card} {:name          "Dashboard Test Card"
                                                         :collection_id collection-id
                                                         :dataset_query (mt/mbql-query orders
                                                                          {:breakout    [!month.created_at],
                                                                           :aggregation [[:sum $subtotal]
                                                                                         [:avg $subtotal]]})
                                                         :creator_id    (mt/user->id :crowberto)}]
          (let [data                   (qp/process-query dataset-query)
                combined-cards-results [(notification.execute/execute-card (:creator_id card) (:id card))]
                cards-with-data        (map
                                        (comp
                                         #'body/add-dashcard-timeline-events
                                         (fn [c d] {:card c :data d}))
                                        (cons card (map :card combined-cards-results))
                                        (cons data (map #(get-in % [:result :data]) combined-cards-results)))]
            (testing "The underlying add-dashcard-timeline-events call adds the timeline events to the card"
              (is (=? [tl-a tl-b] (:timeline_events (#'body/add-dashcard-timeline-events {:card card})))))
            (is (= 2 (count (:timeline_events (first cards-with-data)))))))))))

(deftest subscription-render-omits-timeline-events-test
  (testing "A chart saved with timeline events renders in a subscription, without showing any of the events"
    (mt/dataset test-data
      (mt/with-current-user (mt/user->id :crowberto)
        (let [event-name "Kilroy Was Here"]
          (mt/with-temp [:model/Collection {collection-id :id} {:name "Timeline Collection"}
                         :model/Timeline {timeline-id :id} {:name          "Releases"
                                                            :collection_id collection-id}
                         :model/TimelineEvent _ {:timeline_id timeline-id
                                                 :name        event-name
                                                 :timestamp   #t "2019-05-15T00:00:00Z"}
                         :model/Card {card-id :id}
                         {:display                :line
                          :collection_id          collection-id
                          :dataset_query          (mt/mbql-query orders
                                                    {:aggregation [[:count]]
                                                     :breakout    [!month.created_at]})
                          :visualization_settings {:timeline.selected_timeline_ids [timeline-id]}}
                         :model/Dashboard {dash-id :id} {:collection_id collection-id}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id
                                                                 :card_id      card-id}]
            (let [doc (render.tu/render-dashcard-as-hickory! dashcard-id)]
              (testing "the line chart itself renders"
                (is (seq (hik.s/select (hik.s/tag :path) doc))))
              (testing "the saved event is nowhere in the rendered chart"
                (is (empty? (hik.s/select (hik.s/find-in-text (re-pattern event-name)) doc)))
                (is (not (str/includes? (pr-str doc) event-name)))))))))))

(deftest unknown-column-settings-test
  (testing "Unknown `:column_settings` keys don't break static-viz rendering with a Null Pointer Exception (#27941)."
    (mt/dataset test-data
      (let [q   (mt/mbql-query reviews
                  {:aggregation [[:sum $rating]],
                   :breakout    [!week.created_at $reviewer],
                   :filter      [:between $product_id 0 10]})
            viz {:pivot_table.column_split
                 {:rows    ["REVIEWER"],
                  :columns ["CREATED_AT"],
                  :values  ["sum"]}
                 :column_settings
                 {(format "[\"ref\",[\"field\",%s,{\"base-type\":\"type/DateTime\"}]]" (mt/id :reviews :created_at))
                  {:pivot_table.column_sort_order "ascending"}}}]
        (mt/dataset test-data
          (mt/with-temp [:model/Card                 {card-id :id} {:display                :pivot
                                                                    :dataset_query          q
                                                                    :visualization_settings viz}]
            (testing "the render succeeds with unknown column settings keys"
              (is (seq (render.tu/render-card-as-hickory! card-id))))))))))

(deftest trend-chart-renders-in-alerts-test
  (testing "Trend charts render successfully in Alerts. (#39854)"
    (mt/dataset test-data
      (let [q (mt/mbql-query orders
                {:aggregation [[:count]]
                 :breakout    [!month.created_at]})]
        ;; Alerts are set on Questions. They run through the 'pulse' code the same as subscriptions,
        ;; But will not have any Dashcard data associated, which caused an error in the static-viz render code
        ;; which implicitly expected a DashCard to exist
        ;; Here, we simulate an Alert (NOT a subscription) by only providing a card and not mocking a DashCard.
        (mt/with-temp [:model/Card {card-id :id} {:display       :smartscalar
                                                  :dataset_query q}]
          (let [doc       (render.tu/render-card-as-hickory! card-id)
                span-text (->> doc
                               (hik.s/select (hik.s/tag :span))
                               (mapv (comp first :content))
                               (filter string?)
                               (filter #(str/includes? % "vs.")))]
            ;; we look for content that we are certain comes from a
            ;; successfully rendered trend chart.
            (is (= 1 (count span-text)))))))))

(defn- content-selector
  [content-to-match]
  (fn [loc]
    (let [{:keys [content]} (zip/node loc)]
      (= content content-to-match))))

(defn- parse-transform [s]
  (let [numbers (-> (re-find #"matrix\((.+)\)" s)
                    second
                    (str/split #","))
        keys [:a :b :c :d :e :f]]
    (zipmap keys (map parse-double numbers))))

(deftest axis-selection-for-series-test
  (testing "When the user specifies all series to be on left or right, it will render. (#38839)"
    (mt/dataset test-data
      (let [q   (mt/mbql-query products
                  {:aggregation [[:count]]
                   :breakout    [$category
                                 [:field (mt/id :products :price)
                                  {:base-type :type/Float, :binning {:strategy :default}}]]})
            viz (fn [dir]
                  {:series_settings
                   {:Doohickey {:axis dir}
                    :Gadget    {:axis dir}
                    :Gizmo     {:axis dir}
                    :Widget    {:axis dir}},
                   :graph.dimensions ["PRICE" "CATEGORY"],
                   :graph.metrics    ["count"]})]
        (mt/with-temp [:model/Card {left-card-id :id} {:display                :bar
                                                       :visualization_settings (viz "left")
                                                       :dataset_query          q}
                       :model/Card {right-card-id :id} {:display                :bar
                                                        :visualization_settings (viz "right")
                                                        :dataset_query          q}]
          (testing "Every series on the left correctly only renders left axis."
            (let [doc                (render.tu/render-card-as-hickory! left-card-id)
                  axis-label-element (hik.s/select (content-selector ["Count"]) doc)
                  ;; the axis label has a :transform property like this: "matrix(0,1,-1,0,520,162.3245)"
                  ;; which is explained here: https://developer.mozilla.org/en-US/docs/Web/SVG/Attribute/transform
                  ;; If we assume the 'previous coords' for the label were 0 0, we can ignore most matrix entries,
                  ;; and only really care about the X position, which ends up being the :e entry in the matrix.
                  ;; the '200' is an arbitrary X value that is close-ish to the middle of the chart's graphics
                  ;; which should mean the assertions pass, even if the static-viz output changes a bit.
                  ;; Well, one can hope, at least :)
                  axis-y-transform   (-> axis-label-element
                                         (get-in [0 :attrs :transform])
                                         parse-transform
                                         :e)]
              (is (= 1 (count axis-label-element)))
              (is (> 200 axis-y-transform))))
          (testing "Every series on the right correctly only renders right axis."
            (let [doc                (render.tu/render-card-as-hickory! right-card-id)
                  axis-label-element (hik.s/select (content-selector ["Count"]) doc)
                  axis-y-transform   (-> axis-label-element
                                         (get-in [0 :attrs :transform])
                                         parse-transform
                                         :e)]
              (is (= 1 (count axis-label-element)))
              (is (< 200 axis-y-transform)))))))))

(deftest multiseries-dashcard-render-test
  (testing "Multi-series dashcards render with every series. (#42730)"
    (mt/dataset test-data
      (let [q (mt/mbql-query products
                {:aggregation [[:count]]
                 :breakout    [$category]})]
        (mt/with-temp [:model/Card {card-a-id :id} {:display       :bar
                                                    :dataset_query q}
                       :model/Card {card-b-id :id} {:display       :bar
                                                    :dataset_query q}
                       :model/Dashboard {dash-id :id} {}
                       :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id
                                                               :card_id      card-a-id}
                       :model/DashboardCardSeries _ {:dashboardcard_id dashcard-id
                                                     :card_id          card-b-id}]
          (mt/with-current-user (mt/user->id :rasta)
            (let [card-doc               (render.tu/render-card-as-hickory! card-a-id)
                  dashcard-doc           (render.tu/render-dashcard-as-hickory! dashcard-id)
                  card-path-elements     (hik.s/select (hik.s/tag :path) card-doc)
                  card-paths-count       (count card-path-elements)
                  dashcard-path-elements (hik.s/select (hik.s/tag :path) dashcard-doc)
                  expected-dashcard-paths-count (+ 4 card-paths-count)]
              ;; SVG Path elements are used to draw the bars in a bar graph.
              ;; They are also used to create the axes lines, so we establish a count of a single card's path elements
              ;; to compare against.
              ;; Since we know that the Products sample data has 4 Product categories, we can reliably expect
              ;; that Adding a series to the card that is identical to the first card will result in 4 more path elements.
              (is (= expected-dashcard-paths-count (count dashcard-path-elements))))))))))

(deftest multiseries-dashcard-render-filters-test
  (testing "Multi-series dashcards render with every series properly filtered (#39083)"
    (mt/dataset test-data
      (let [q (mt/mbql-query orders
                {:aggregation [[:count]]
                 :breakout    [!month.created_at]})]
        (mt/with-temp [:model/Card {card-a-id :id} {:name          "series_a"
                                                    :display       :bar
                                                    :dataset_query q}
                       :model/Card {card-b-id :id} {:name          "series_b"
                                                    :display       :bar
                                                    :dataset_query q}
                       :model/Dashboard {dash-id :id} {:parameters [{:name      "Date Filter"
                                                                     :id        "944bba5f"
                                                                     :type      :date/month-year
                                                                     :sectionId "date"}]}
                       :model/DashboardCard {dashcard-id :id}
                       {:dashboard_id dash-id
                        :card_id      card-a-id
                        :visualization_settings
                        {:graph.dimensions ["CREATED_AT"],
                         :series_settings  {"series_a" {:color "#AAA"}
                                            "series_b" {:color "#BBB"}}
                         :graph.metrics    ["count"]}
                        :parameter_mappings
                        [{:parameter_id "944bba5f"
                          :card_id      card-a-id
                          :target       [:dimension [:field (mt/id :orders :created_at) {:base-type :type/DateTime}]]}
                         {:parameter_id "944bba5f"
                          :card_id      card-b-id
                          :target       [:dimension [:field (mt/id :orders :created_at) {:base-type :type/DateTime}]]}]}
                       :model/DashboardCardSeries _ {:dashboardcard_id dashcard-id
                                                     :card_id          card-b-id}]
          (mt/with-current-user (mt/user->id :rasta)
            (let [dashcard-doc           (render.tu/render-dashcard-as-hickory!
                                          dashcard-id
                                          [{:value     "2019-05"
                                            :id        "944bba5f"
                                            :sectionId "date"
                                            :type      :date/month-year
                                            :target    [:dimension [:field (mt/id :orders :created_at) {:base-type :type/DateTime}]]}])
                  dashcard-path-elements (hik.s/select (hik.s/tag :path) dashcard-doc)
                  ;; the series bars each have distinct colours, so we can group by those attrs to get a count.
                  ;; and remove any paths that are 'transparent'
                  series-counts          (-> (group-by #(get-in % [:attrs :fill]) dashcard-path-elements)
                                             (dissoc "none")
                                             (update-vals count))]
              ;; The series count should be 1 for each series, since we're filtering by a single month of the year
              ;; and each question is set up with a breakout on :created_at by :month, so filtering on a single month produces just 1 bar.
              (is (= [1 1]
                     (vals series-counts))))))))))

(defn- render-card
  [render-type card data]
  (body/render render-type :attachment (channel.render/defaulted-timezone card) card nil data))

(deftest render-cards-are-thread-safe-test-for-js-visualization
  (mt/with-temp [:model/Card card {:dataset_query          (mt/mbql-query orders
                                                             {:aggregation [[:count]]
                                                              :breakout    [$orders.created_at]
                                                              :limit       1})
                                   :display                :line
                                   :visualization_settings {:graph.dimensions ["CREATED_AT"]
                                                            :graph.metrics    ["count"]}}]
    (let [data (:data (qp/process-query (:dataset_query card)))]
      (is (every? some? (mt/repeat-concurrently 3 #(render-card :javascript_visualization card data)))))))

(deftest render-cards-are-thread-safe-test-for-table
  (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query venues {:limit 1})
                                   :display       :table}]
    (let [data (:data (qp/process-query (:dataset_query card)))]
      (is (every? some? (mt/repeat-concurrently 3 #(render-card :table card data)))))))

(deftest table-renders-respect-dashcard-viz-settings
  (testing "Rendered Tables respect the provided viz-settings on the dashcard."
    (mt/dataset test-data
      (mt/with-temp [:model/Card {card-id :id} {:display       :table
                                                :dataset_query {:database (mt/id)
                                                                :type     :query
                                                                :query    {:source-table (mt/id :orders)}}
                                                :visualization_settings
                                                {:table.cell_column "SUBTOTAL"
                                                 :column_settings   {(format "[\"ref\",[\"field\",%d,null]]" (mt/id :orders :subtotal))
                                                                     {:column_title "SUB CASH MONEY"}}}}
                     :model/Dashboard {dashboard-id :id} {}
                     :model/DashboardCard {dashcard-id :id}  {:dashboard_id dashboard-id
                                                              :card_id      card-id
                                                              :visualization_settings
                                                              {:table.cell_column "TOTAL"
                                                               :column_settings   {(format "[\"ref\",[\"field\",%d,null]]" (mt/id :orders :total))
                                                                                   {:column_title "CASH MONEY"}}}}]
        (mt/with-current-user (mt/user->id :rasta)
          (let [card-doc        (render.tu/render-card-as-hickory! card-id)
                card-header-els (hik.s/select (hik.s/tag :th) card-doc)
                dashcard-doc    (render.tu/render-dashcard-as-hickory! dashcard-id)
                dash-header-els (hik.s/select (hik.s/tag :th) dashcard-doc)
                card-header     ["ID" "User ID" "Product ID" "SUB CASH MONEY" "Tax"
                                 "Total" "Discount ($)" "Created At" "Quantity"]
                dashcard-header ["ID" "User ID" "Product ID" "SUB CASH MONEY" "Tax"
                                 "CASH MONEY" "Discount ($)" "Created At" "Quantity"]]
            (is (= {:card     card-header
                    :dashcard dashcard-header}
                   {:card     (mapcat :content card-header-els)
                    :dashcard (mapcat :content dash-header-els)}))))))))

(deftest table-renders-range-conditional-formatting-on-decimal-columns
  (testing "range/gradient formatting colors BigDecimal cells in the email renderer (GDGT-2412)"
    (mt/dataset test-data
      (mt/with-temp [:model/Card {card-id :id}
                     {:display :table
                      :dataset_query (mt/native-query
                                      {:query "SELECT * FROM (VALUES (CAST(0.1 AS DECIMAL(10,4))), (0.5), (0.9)) t(pct)"})
                      :visualization_settings
                      {:table.column_formatting
                       [{:columns ["PCT"]
                         :type "range"
                         :min_type "custom" :min_value 0
                         :max_type "custom" :max_value 1
                         :colors ["#ffffff" "#ff0000"]
                         :id 0}]}}]
        (mt/with-current-user (mt/user->id :rasta)
          (let [cells (hik.s/select (hik.s/tag :td) (render.tu/render-card-as-hickory! card-id))]
            (is (every? #(some-> % :attrs :style (str/includes? "background-color")) cells))))))))

(deftest table-renders-respect-conditional-formatting
  (testing "Rendered Tables respect the conditional formatting on a card."
    (let [ids-to-colour [1 2 3 5 8 13]]
      (mt/dataset test-data
        (mt/with-temp [:model/Card {card-id :id} {:display       :table
                                                  :dataset_query {:database (mt/id)
                                                                  :type     :query
                                                                  :query    {:source-table (mt/id :orders)}}
                                                  :visualization_settings
                                                  {:table.column_formatting
                                                   (into []
                                                         (map-indexed
                                                          (fn [idx id-to-colour]
                                                            {:columns       ["ID"]
                                                             :type          "single"
                                                             :operator      "="
                                                             :value         id-to-colour
                                                             :color         "#A989C5"
                                                             :highlight_row false
                                                             :id            idx})
                                                          ids-to-colour))}}]
          (mt/with-current-user (mt/user->id :rasta)
            (let [card-doc     (render.tu/render-card-as-hickory! card-id)
                  card-row-els (hik.s/select (hik.s/tag :tr) card-doc)]
              (is (= (mapv str ids-to-colour)
                     (keep
                      (fn [{:keys [attrs] :as el}]
                        (let [style-str (:style attrs)]
                          (when (str/includes? style-str "background-color")
                            (-> el :content first))))
                      (mapcat :content (take 20 card-row-els))))))))))))

(deftest table-renders-conditional-formatting-even-with-hidden-column
  (testing "Rendered Tables respect the conditional formatting on a card."
    (let [ids-to-colour [1 2 3 5 8 13]]
      (mt/dataset test-data
        (mt/with-temp [:model/Card {card-id :id} {:display       :table
                                                  :dataset_query {:database (mt/id)
                                                                  :type     :query
                                                                  :query    {:source-table (mt/id :orders)}}
                                                  :visualization_settings
                                                  {:table.columns
                                                   [{:name "ID" :enabled false}
                                                    {:name "TOTAL" :enabled true}
                                                    {:name "TAX" :enabled true}
                                                    {:name "USER_ID" :enabled true}
                                                    {:name "CREATED_AT" :enabled true}
                                                    {:name "QUANTITY" :enabled true}
                                                    {:name "SUBTOTAL" :enabled true}
                                                    {:name "PRODUCT_ID" :enabled true}
                                                    {:name "DISCOUNT" :enabled true}]
                                                   :table.column_formatting
                                                   (into []
                                                         (map-indexed
                                                          (fn [idx id-to-colour]
                                                            {:columns       ["ID"]
                                                             :type          "single"
                                                             :operator      "="
                                                             :value         id-to-colour
                                                             :color         "#A989C5"
                                                             :highlight_row true
                                                             :id            idx})
                                                          ids-to-colour))}}]
          (mt/with-current-user (mt/user->id :rasta)
            (let [card-doc     (render.tu/render-card-as-hickory! card-id)
                  card-row-els (hik.s/select (hik.s/tag :tr) card-doc)]
              (is (=  ids-to-colour
                      (keep
                       (fn [[id row-els]]
                         (let [{:keys [attrs]} (first row-els)
                               style-str       (:style attrs)]
                           (when (str/includes? style-str "background-color")
                             id)))
                       (map vector
                            (range)
                            (map :content (take 20 card-row-els)))))))))))))

(deftest table-renders-excludes-pivot-grouping
  (testing "Rendered Tables respect the provided viz-settings on the dashcard."
    (mt/dataset test-data
      (mt/with-temp [:model/Card {card-id :id}
                     {:display                :pivot
                      :visualization_settings {:pivot_table.column_split
                                               {:rows    ["CATEGORY"]
                                                :columns ["CREATED_AT"]
                                                :values  ["sum"]}
                                               :column_settings
                                               {"[\"name\",\"sum\"]" {:number_style       "currency"
                                                                      :currency_in_header false}}}
                      :dataset_query          (mt/mbql-query products
                                                {:aggregation [[:sum $price]]
                                                 :breakout    [$category !year.created_at]})}]
        (mt/with-current-user (mt/user->id :rasta)
          (let [card-doc        (render.tu/render-pivot-card-as-hickory! card-id)
                card-header-els (hik.s/select (hik.s/tag :th) card-doc)
                headers         (mapv (comp first :content) card-header-els)]
            ;; A pivot card renders as an assembled (transposed) table: the row-dimension label is the
            ;; top-left header, the pivot-grouping column is excluded, and row/grand totals are added.
            (is (= "Category" (first headers)))
            (is (not (some #{"pivot-grouping"} headers)))
            (is (some #{"Row totals"} headers))
            (is (> (count headers) 3))))))))

(deftest render-sankey-chart-test
  (testing "The static-viz sankey chart renders correctly."
    (mt/dataset test-data
      (let [q       (mt/mbql-query products
                      {:aggregation  [[:count]]
                       :breakout     [$category
                                      [:field (mt/id :products :price) {:base-type :type/Float
                                                                        :binning    {:strategy :default}}]]})
            card    {:name           "sankey-test"
                     :display        :sankey
                     :dataset_query  q
                     :visualization_settings
                     {:sankey.source "CATEGORY"
                      :sankey.target "PRICE"
                      :sankey.value  "count"}}]
        (mt/with-temp [:model/Card {card-id :id} card]
          (let [doc (render.tu/render-card-as-hickory! card-id)
                category-text (->> (hik.s/select (hik.s/find-in-text #"Doohickey") doc)
                                   (map (fn [el] (-> el :content first)))
                                   first)]
            (testing "Renders with at least one category name visible"
              (is (= "Doohickey" category-text)))))))))

(deftest render-treemap-chart-test
  (testing "The static-viz treemap chart renders correctly."
    (mt/dataset test-data
      (let [q       (mt/mbql-query products
                      {:aggregation  [[:count]]
                       :breakout     [$category $vendor]})
            card    {:name           "treemap-test"
                     :display        :treemap
                     :dataset_query  q
                     :visualization_settings
                     {:treemap.grouping     "CATEGORY"
                      :treemap.sub_grouping "VENDOR"
                      :treemap.value        "count"}}]
        (mt/with-temp [:model/Card {card-id :id} card]
          (let [doc (render.tu/render-card-as-hickory! card-id)
                category-text (->> (hik.s/select (hik.s/find-in-text #"Doohickey") doc)
                                   (map (fn [el] (-> el :content first)))
                                   first)]
            (testing "Renders with at least one category name visible"
              (is (= "Doohickey" category-text)))))))))

(deftest render-region-map-static-viz-test
  (testing "The static-viz region (choropleth) map renders as an image, not an error card.
            React 19's scheduler references MessageChannel, which the GraalJS render context must polyfill."
    (mt/with-temp [:model/Card card
                   {:name                   "region-map-test"
                    :display                :map
                    :visualization_settings {:map.type      "region"
                                             :map.region    "us_states"
                                             :map.dimension "STATE"
                                             :map.metric    "METRIC"}
                    :dataset_query          (mt/native-query
                                             {:query (str "SELECT 'CA' AS state, 99999 AS metric "
                                                          "UNION ALL SELECT 'NY' AS state, 11111 AS metric")})}]
      (let [data (:data (qp/process-query (:dataset_query card)))
            part (body/render :region_map :attachment "UTC" card nil data)]
        (is (= :img (-> part :content second first))
            "Region map renders as an image, not a degraded table or an error card")))))

(deftest render-correct-day-of-week-test
  (testing "The static-viz bar chart renders with the correct start of the week."
    (mt/with-temporary-setting-values [start-of-week "monday"]
      (mt/dataset test-data
        (let [q    (mt/mbql-query products
                     {:aggregation [[:sum $price]]
                      :breakout    [$category
                                    !day-of-week.created_at]})
              card {:name                   "bar-test"
                    :display                :bar
                    :dataset_query          q
                    :visualization_settings {:graph.dimensions ["CREATED_AT"]
                                             :graph.metrics ["sum"]}}]
          (mt/with-temp [:model/Card {card-id :id} card]
            (let [doc            (render.tu/render-card-as-hickory! card-id)
                  weekday-names  #{"Monday" "Tuesday" "Wednesday" "Thursday" "Friday" "Saturday" "Sunday"}
                  first-day-text (->> (hik.s/select (hik.s/tag :text) doc)
                                      (map (fn [el] (-> el :content first)))
                                      (map str/trim)
                                      (filter weekday-names)
                                      first)]
              (testing "Renders with correct day of week first"
                (is (= "Monday" first-day-text))))))))))

(deftest render-correct-custom-date-style
  (testing "The static-viz respects custom formatting for temporal axis label"
    (mt/with-temporary-setting-values [custom-formatting {:type/Temporal
                                                          {:date_style "YYYY/M/D"
                                                           :date_separator "/"}}]
      (mt/dataset test-data
        (let [q    (mt/mbql-query products
                     {:aggregation [[:count]]
                      :breakout    [!month.created_at]})
              card {:name                   "bar-test"
                    :display                :bar
                    :dataset_query          q
                    :visualization_settings {:graph.dimensions ["CREATED_AT"]
                                             :graph.metrics ["count"]}}]
          (mt/with-temp [:model/Card {card-id :id} card]
            (let [doc    (render.tu/render-card-as-hickory! card-id)
                  label  (->> (hik.s/select (hik.s/tag :text) doc)
                              (map (fn [el] (-> el :content first)))
                              (take-last 3)
                              (map str/trim)
                              first)]
              (testing "Renders with correct day of week first"
                (is (= "2018/4" label))))))))))

(deftest render-correct-whitelabel-colors
  (when config/ee-available?
    (testing "The static-viz respects custom whitelabel colors"
      (mt/with-premium-features #{:whitelabel}
        (mt/with-temporary-setting-values [application-colors {:accent0 "#0005FF"}]
          (mt/dataset test-data
            (let [q    (mt/mbql-query products
                         {:aggregation [[:count]]
                          :breakout    [!month.created_at]})
                  card {:name                   "bar-test"
                        :display                :bar
                        :dataset_query          q
                        :visualization_settings {:graph.dimensions ["CREATED_AT"]
                                                 :graph.metrics ["count"]}}]
              (mt/with-temp [:model/Card {card-id :id} card]
                (let [doc    (render.tu/render-card-as-hickory! card-id)
                      svg    (html doc)]
                  (testing "Renders with custom whitelabel color"
                    (is (str/includes? svg "#0005FF"))))))))))))

(deftest order-data-handles-duplicated-table-columns-test
  (testing "order-data function handles duplicated table columns correctly (#62053)"
    (let [test-cols [{:name "ID" :display_name "ID" :base_type :type/BigInteger}
                     {:name "NAME" :display_name "Name" :base_type :type/Text}]
          test-rows [[1 "Alice"] [2 "Bob"]]
          test-data {:cols test-cols :rows test-rows}
          ;; Simulate duplicated table columns viz settings
          viz-settings {:table.columns
                        [{:name "ID"
                          :enabled true}
                         {:name "ID" ; duplicate
                          :enabled true}
                         {:name "NAME"
                          :enabled true}]}
          [ordered-cols ordered-rows] (#'body/order-data test-data viz-settings)]
      (testing "should return cols without errors"
        (is (= 2 (count ordered-cols)))
        (is (= "ID" (:name (first ordered-cols))))
        (is (= "NAME" (:name (second ordered-cols)))))
      (testing "should return rows without errors"
        (is (= 2 (count ordered-rows)))
        (is (= [1 "Alice"] (first ordered-rows)))
        (is (= [2 "Bob"] (second ordered-rows)))))))

(deftest order-data-respect-table-columns-order-test
  (testing "order-data respect table-columns order from viz-settings (#62053)"
    (let [col-names ["ID" "NAME" "EMAIL" "PHONE" "ADDRESS" "CITY" "STATE" "ZIP" "COUNTRY" "CREATED_AT"]
          test-cols (vec (for [col-name col-names]
                           {:name         col-name
                            :display_name col-name
                            :base_type    :type/Text}))
          test-rows [[1 "Alice" "alice@example.com" "555-1234" "123 Main St" "Boston" "MA" "02101" "USA" "2024-01-01"]]
          test-data {:cols test-cols :rows test-rows}
          reordered-names ["EMAIL" "NAME" "CITY" "STATE" "ZIP" "ID" "PHONE" "ADDRESS" "COUNTRY" "CREATED_AT"]
          viz-settings {:table.columns
                        (vec (for [col-name reordered-names]
                               {:name col-name
                                :enabled true}))}
          [ordered-cols ordered-rows] (#'body/order-data test-data viz-settings)]
      (testing "cols should follow table-columns order"
        (is (= reordered-names (map :name ordered-cols))))
      (testing "rows should be reordered to match columns"
        (is (= ["alice@example.com" "Alice" "Boston" "MA" "02101" 1 "555-1234" "123 Main St" "USA" "2024-01-01"]
               (first ordered-rows)))))))

(deftest render-table-with-remapped-with-custom-columns-order-test
  (mt/with-column-remappings [orders.product_id products.title]
    (testing "order-data respect table-columns order from viz-settings and keep remapped columns (#62053)"
      (mt/with-temp [:model/Card card {:dataset_query          (mt/mbql-query orders {:limit 1})
                                       :visualization_settings {:table.columns
                                                                (vec (for [col-name ["QUANTITY" "CREATED_AT" "DISCOUNT" "TOTAL" "TAX" "SUBTOTAL" "USER_ID" "ID" "PRODUCT_ID"]]
                                                                       {:name col-name
                                                                        :enabled true}))}}]
        ;; trigger render to gather prep-data for rendering
        (let [table (body/render :table nil "UTC" card nil  (:data (:result (notification.execute/execute-card (mt/user->id :crowberto) (:id card)))))]
          (is (=  ["Quantity"
                   "Created At"
                   "Discount ($)"
                   "Total"
                   "Tax"
                   "Subtotal"
                   "User ID"
                   "ID"
                   "Product ID [external remap]"]
                  (map (comp :title second) (-> table :content second (nth 2) second last)))))))))

(def ^:private pivot-test-split
  "Single-measure pivot split shared by the render-pivot tests (rows R, cols C, measure m)."
  {:rows ["R"] :columns ["C"] :values ["m"]})

(def ^:private pivot-test-data
  "A `:pivot` query result: rows R, cols C, single measure m, plus the pivot-grouping column the QP emits.
  `:pivot-export-options` carries the row/col/measure column indexes in the pivot-grouping-free space (R=0, C=1, m=2)."
  {:cols                 [{:name "R" :display_name "R" :base_type :type/Text}
                          {:name "C" :display_name "C" :base_type :type/Text}
                          {:name "pivot-grouping" :display_name "pivot-grouping" :base_type :type/Integer}
                          {:name "m" :display_name "m" :base_type :type/Integer}]
   :rows                 [["a" "x" 0 10] ["a" "y" 0 20] ["b" "x" 0 30] ["b" "y" 0 40]]
   :format-rows?         true
   :pivot-export-options {:pivot-rows [0] :pivot-cols [1] :pivot-measures [2]}})

(deftest ^:parallel render-pivot-test
  (let [pcard {:display :pivot :visualization_settings {:pivot_table.column_split pivot-test-split}}]
    (testing "a pivot card renders as an assembled (transposed) pivot table"
      (let [part (body/render :pivot :inline "UTC" pcard nil pivot-test-data)
            h    (html (:content part))]
        (is (= :table (-> part :content first)))
        (is (nil? (:attachments part)))
        (is (not (str/includes? h "pivot-grouping")))
        (is (every? #(str/includes? h %) ["x" "y" "a" "b" "10" "20" "30" "40"]))
        ;; transposed pivot: header (x, y) + a + b + grand-totals row = 4 <tr> (a flat table would be 5)
        (is (= 4 (count (re-seq #"<tr" h))))))
    (testing "measures are derived from the non row/col columns when the QP left :pivot-measures empty"
      ;; happens when the split's measure name doesn't resolve to a result column (e.g. a casing mismatch)
      (let [data (assoc-in pivot-test-data [:pivot-export-options :pivot-measures] [])
            h    (html (:content (body/render :pivot :inline "UTC" pcard nil data)))]
        (is (not (str/includes? h "pivot-grouping")))
        (is (every? #(str/includes? h %) ["x" "y" "a" "b" "10" "20" "30" "40"]))))
    (testing "a pivot card with no column split degrades to a flat table without erroring"
      (let [part (body/render :pivot :inline "UTC"
                              {:display :pivot :visualization_settings {}} nil
                              {:cols [{:name "a" :display_name "a" :base_type :type/Text}
                                      {:name "b" :display_name "b" :base_type :type/Number}]
                               :rows [["x" 1]]})]
        (is (some? (:content part)))))
    (testing "the card's conditional formatting colors the measure value cells"
      (mt/with-dynamic-fn-redefs [js.color/cell-background-colors (fn [_data _settings queries]
                                                                    (mapv (fn [[cell _row-index _col-name]]
                                                                            (when (formatter/NumericWrapper? cell)
                                                                              "rgb(1, 2, 3)"))
                                                                          queries))]
        (let [pcard {:display                :pivot
                     :visualization_settings {:pivot_table.column_split pivot-test-split
                                              :table.column_formatting [{:type     "single"
                                                                         :columns  ["m"]
                                                                         :color    "#ff0000"
                                                                         :operator ">"
                                                                         :value    0}]}}
              h     (html (:content (body/render :pivot :inline "UTC" pcard nil pivot-test-data)))]
          ;; numeric cells get the (stubbed) conditional-formatting background; headers/labels don't
          (is (str/includes? h "rgb(1, 2, 3)")))))))

(deftest render-pivot-conditional-formatting-test
  (testing "pivot value cells get value-based conditional-formatting colors via the real shared color JS"
    (let [render-with (fn [formatting]
                        (let [settings (cond-> {:pivot_table.column_split pivot-test-split}
                                         formatting (assoc :table.column_formatting formatting))]
                          (html (:content (body/render :pivot :inline "UTC"
                                                       {:display :pivot :visualization_settings settings}
                                                       nil pivot-test-data)))))]
      (testing "a `>` rule colors the matching measure cells"
        (is (str/includes? (render-with [{:type     "single"
                                          :columns  ["m"]
                                          :color    "#ff0000"
                                          :operator ">"
                                          :value    25}])
                           "background-color")))
      (testing "no conditional formatting means no cell background colors"
        (is (not (str/includes? (render-with nil) "background-color")))))))

(deftest render-pivot-empty-cell-conditional-formatting-test
  (testing "is-null rule colors pivot cells without data (#41708)"
    (let [settings {:pivot_table.column_split pivot-test-split
                    :pivot.show_row_totals    false
                    :pivot.show_column_totals false
                    :table.column_formatting  [{:type     "single"
                                                :columns  ["m"]
                                                :color    "#ff0000"
                                                :operator "is-null"
                                                :value    ""}]}
          data     (update pivot-test-data :rows pop)
          h        (html (:content (body/render :pivot :inline "UTC"
                                                {:display :pivot :visualization_settings settings}
                                                nil data)))]
      (is (= 1 (count (re-seq #"background-color" h)))))))

(deftest render-pivot-null-column-header-conditional-formatting-test
  (testing "is-null rule leaves null numeric column headers uncolored (#41708)"
    (let [settings {:pivot_table.column_split {:rows ["R"] :columns ["C1" "C2"] :values ["m"]}
                    :pivot.show_row_totals    false
                    :pivot.show_column_totals false
                    :table.column_formatting  [{:type     "single"
                                                :columns  ["m"]
                                                :color    "#ff0000"
                                                :operator "is-null"
                                                :value    ""}]}
          data     {:cols                 [{:name "R" :display_name "R" :base_type :type/Text}
                                           {:name "C1" :display_name "C1" :base_type :type/Integer}
                                           {:name "C2" :display_name "C2" :base_type :type/Integer}
                                           {:name "pivot-grouping" :display_name "pivot-grouping" :base_type :type/Integer}
                                           {:name "m" :display_name "m" :base_type :type/Integer}]
                    :rows                 [["a" 1 nil 0 10] ["a" 1 5 0 20] ["b" 1 5 0 30]]
                    :format-rows?         true
                    :pivot-export-options {:pivot-rows [0] :pivot-cols [1 2] :pivot-measures [3]}}
          h        (html (:content (body/render :pivot :inline "UTC"
                                                {:display :pivot :visualization_settings settings}
                                                nil data)))]
      (is (= 1 (count (re-seq #"background-color" h)))))))

(deftest render-pivot-multi-measure-conditional-formatting-test
  (testing "with multiple measures, conditional formatting maps to the correct measure column"
    ;; Two measures: m1 values are all < 50, m2 values all > 50, and the rule targets m2 (> 50). If cell-bg's
    ;; (mod vpos measure-count) mis-maps value columns to measures, the m2 cells would be labeled m1 (no rule ->
    ;; uncolored) and the m1 cells labeled m2 (11-44, not > 50 -> uncolored) -- so the m2 cells being the colored
    ;; ones confirms the measure mapping. Totals are off so only the data cells remain.
    (let [split    {:rows ["R"] :columns ["C"] :values ["m1" "m2"]}
          cols     [{:name "R" :display_name "R" :base_type :type/Text}
                    {:name "C" :display_name "C" :base_type :type/Text}
                    {:name "pivot-grouping" :display_name "pivot-grouping" :base_type :type/Integer}
                    {:name "m1" :display_name "m1" :base_type :type/Integer}
                    {:name "m2" :display_name "m2" :base_type :type/Integer}]
          data     {:cols                 cols
                    :rows                 [["a" "x" 0 11 100] ["a" "y" 0 22 200]
                                           ["b" "x" 0 33 300] ["b" "y" 0 44 400]]
                    :format-rows?         true
                    :pivot-export-options {:pivot-rows [0] :pivot-cols [1] :pivot-measures [2 3]}}
          settings {:pivot_table.column_split split
                    :pivot.show_row_totals    false
                    :pivot.show_column_totals false
                    :table.column_formatting  [{:type     "single"
                                                :columns  ["m2"]
                                                :color    "#ff0000"
                                                :operator ">"
                                                :value    50}]}
          h        (html (:content (body/render :pivot :inline "UTC"
                                                {:display :pivot :visualization_settings settings}
                                                nil data)))]
      (testing "both measures' values render"
        (is (every? #(str/includes? h %) ["11" "22" "33" "44" "100" "200" "300" "400"])))
      (testing "only the four m2 value cells (> 50) are colored"
        (is (= 4 (count (re-seq #"background-color" h))))))))

(def ^:private simple-pivot-cols
  [{:name "CATEGORY" :display_name "Category" :base_type :type/Text}
   {:name "SOURCE"   :display_name "Source"   :base_type :type/Text}
   {:name "count"    :display_name "Count"    :base_type :type/Integer}])

(def ^:private simple-pivot-rows
  "Ordered by category then source, as a two-breakout query returns them: sorted within each category but not
  overall, so the browser sorts both axes."
  [["Gizmo" "Google" 1] ["Gizmo" "Organic" 2]
   ["Widget" "Affiliate" 3] ["Widget" "Google" 4]])

(def ^:private simple-pivot-settings
  {:table.pivot true :table.pivot_column "SOURCE" :table.cell_column "count"})

(defn- rendered-grid
  "The text of every <th> and <td> of a rendered part, one vector per <tr>."
  [part]
  (for [tr (render.tu/nodes-with-tag (:content part) :tr)]
    (->> (tree-seq #(and (seqable? %) (not (map? %)) (not (string? %))) seq tr)
         (filter #(and (vector? %) (#{:th :td} (first %))))
         (mapv last))))

(defn- render-simple-pivot
  ([viz-settings] (render-simple-pivot viz-settings simple-pivot-cols simple-pivot-rows))
  ([viz-settings cols rows]
   (body/render :table :inline "UTC" {:display :table :visualization_settings viz-settings} nil
                {:cols cols :rows rows :viz-settings viz-settings})))

(deftest ^:parallel simple-pivot-test
  (testing "a Table card with the \"Pivot table\" toggle on renders as the browser's simple pivot (#76931)"
    (is (= [["Category" "Affiliate" "Google" "Organic"]
            ["Gizmo"    ""          "1"      "2"]
            ["Widget"   "3"         "4"      ""]]
           (rendered-grid (render-simple-pivot simple-pivot-settings)))))
  (testing "string-keyed settings pivot too"
    (is (= (rendered-grid (render-simple-pivot simple-pivot-settings))
           (rendered-grid (render-simple-pivot (update-keys simple-pivot-settings name))))))
  (testing "the row-label header is the column's display name; a column title override is ignored, as in the browser"
    (let [card {:display                :table
                :visualization_settings {:column_settings {"[\"name\",\"CATEGORY\"]" {:column_title "Cat"}}}}
          part (body/render :table :inline "UTC" card nil
                            {:cols simple-pivot-cols :rows simple-pivot-rows :viz-settings simple-pivot-settings})]
      (is (= "Category" (ffirst (rendered-grid part))))))
  (testing "the flat table is unchanged when the toggle does not apply"
    (let [flat (html (:content (render-simple-pivot {})))]
      (doseq [[reason settings] [["toggle off"           (assoc simple-pivot-settings :table.pivot false)]
                                 ["unknown pivot column" (assoc simple-pivot-settings :table.pivot_column "NOPE")]
                                 ["cell column missing"  (dissoc simple-pivot-settings :table.cell_column)]
                                 ["pivot and cell alike" (assoc simple-pivot-settings :table.cell_column "SOURCE")]]]
        (testing reason
          (is (= flat (html (:content (render-simple-pivot settings)))))))))
  (testing "a result with fewer than three columns stays flat"
    (let [cols [{:name "SOURCE" :display_name "Source" :base_type :type/Text}
                {:name "count"  :display_name "Count"  :base_type :type/Integer}]
          rows [["Google" 1] ["Organic" 2]]]
      (is (= [["Source" "Count"] ["Google" "1"] ["Organic" "2"]]
             (rendered-grid (render-simple-pivot simple-pivot-settings cols rows))))))
  (testing "a result with more than three columns pivots, ignoring the extra columns (#84401)"
    (let [cols (into [(first simple-pivot-cols)
                      (second simple-pivot-cols)
                      {:name "extra" :display_name "Extra" :base_type :type/Text}]
                     (drop 2 simple-pivot-cols))
          rows (mapv (fn [[category source cnt]] [category source "x" cnt]) simple-pivot-rows)]
      (is (= [["Category" "Affiliate" "Google" "Organic"]
              ["Gizmo"    ""          "1"      "2"]
              ["Widget"   "3"         "4"      ""]]
             (rendered-grid (render-simple-pivot simple-pivot-settings cols rows))))))
  (testing "the first column that is neither the pivot nor the cell column holds the row labels"
    (let [cols (into [{:name "extra" :display_name "Extra" :base_type :type/Text}] simple-pivot-cols)
          rows (mapv #(into ["x"] %) simple-pivot-rows)]
      (is (= [["Extra" "Google" "Organic" "Affiliate"]
              ["x"     "4"      "2"       "3"]]
             (rendered-grid (render-simple-pivot simple-pivot-settings cols rows))))))
  (testing "a repeated (normal, pivot) pair shows the last row's value, as in the browser"
    (is (= [["Category" "Google"]
            ["Gizmo"    "2"]]
           (rendered-grid (render-simple-pivot simple-pivot-settings simple-pivot-cols
                                               [["Gizmo" "Google" 1] ["Gizmo" "Google" 2]]))))))

(deftest simple-pivot-row-limit-test
  (testing "the grid is built from every row, not only the first attachment-table-row-limit rows"
    (mt/with-temporary-setting-values [attachment-table-row-limit 2]
      (is (= [["Category" "Affiliate" "Google" "Organic"]
              ["Gizmo"    ""          "1"      "2"]
              ["Widget"   "3"         "4"      ""]]
             (rendered-grid (render-simple-pivot simple-pivot-settings)))))))

(deftest ^:parallel simple-pivot-compare-values-test
  (let [day (fn [d] (java.time.LocalDate/of 2024 1 (int d)))]
    (doseq [[a b expected] [[nil nil 0] [nil "a" -1] ["a" nil 1] [nil 1 -1] [nil {:a 1} -1] [{:a 1} nil 1]
                            ["a" "b" -1] ["b" "a" 1] ["a" "a" 0]
                            [1 2.5 -1] [3N 2 1] [2 2.0 0]
                            [(day 1) (day 2) -1] [:a :b -1] [false true -1]
                            ["1" 1 0] [(day 1) "2024-01-01" 0] [{:a 1} {:b 2} 0]]]
      (testing (pr-str [a b])
        (is (= expected (Integer/signum (int (#'body/compare-pivot-values a b)))))))))

(deftest ^:parallel simple-pivot-order-test
  (testing "a native query's deliberate row order is kept when the rows are not sorted within groups"
    (is (= [["Category" "Organic" "Google"]
            ["Widget"   "1"       ""]
            ["Gizmo"    ""        "2"]]
           (rendered-grid (render-simple-pivot simple-pivot-settings simple-pivot-cols
                                               [["Widget" "Organic" 1] ["Gizmo" "Google" 2]])))))
  (testing "rows sorted descending within groups sort the headings descending"
    (is (= [["Category" "Organic" "Google"]
            ["Gizmo"    "2"       "1"]
            ["Widget"   "4"       "3"]]
           (rendered-grid (render-simple-pivot simple-pivot-settings simple-pivot-cols
                                               [["Gizmo" "Organic" 2] ["Gizmo" "Google" 1]
                                                ["Widget" "Organic" 4] ["Widget" "Google" 3]])))))
  (testing "nil pivot values sort first and get an empty heading"
    (is (= [["Category" ""  "Google"]
            ["Gizmo"    "1" "2"]
            ["Widget"   "3" "4"]]
           (rendered-grid (render-simple-pivot simple-pivot-settings simple-pivot-cols
                                               [["Gizmo" nil 1] ["Gizmo" "Google" 2]
                                                ["Widget" nil 3] ["Widget" "Google" 4]]))))
    (is (= [nil nil 1 2] (sort @#'body/compare-pivot-values [2 nil 1 nil]))))
  (testing "numeric pivot values are formatted as headings and sorted numerically"
    (let [cols [{:name "CATEGORY" :display_name "Category" :base_type :type/Text}
                {:name "YEAR"     :display_name "Year"     :base_type :type/Integer}
                {:name "count"    :display_name "Count"    :base_type :type/Integer}]]
      (is (= [["Category" "2" "10"]
              ["Gizmo"    "1" "2"]
              ["Widget"   "3" "4"]]
             (rendered-grid (render-simple-pivot (assoc simple-pivot-settings :table.pivot_column "YEAR") cols
                                                 [["Gizmo" 2 1] ["Gizmo" 10 2] ["Widget" 2 3] ["Widget" 10 4]])))))))

(deftest ^:parallel simple-pivot-sort-state-test
  (testing "no row sequence leaves a grouped sort state both ascending and descending within groups"
    ;; every sequence of four rows over these values and groups, and every state along the way
    (let [row-choices (for [value [nil 1 2 "a"], group [:x :y]] [value group])
          row-seqs    (reduce (fn [acc _] (for [rows acc, row row-choices] (conj rows row)))
                              [[]]
                              (range 4))]
      (is (empty? (for [rows  row-seqs
                        state (reductions (fn [state [value group]] (#'body/track-order state value group))
                                          @#'body/unsorted-state
                                          rows)
                        :when (and (:grouped? state) (:group-asc state) (:group-desc state))]
                    rows))))))

(deftest simple-pivot-conditional-formatting-test
  (let [render-with (fn [rule]
                      (html (:content (render-simple-pivot (assoc simple-pivot-settings
                                                                  :table.column_formatting [rule])))))]
    (testing "a value rule on the cell column colors the matching cells, and nothing else"
      (is (= 2 (count (re-seq #"background-color"
                              (render-with {:type "single" :columns ["count"] :color "#ff0000"
                                            :operator ">" :value 2}))))))
    (testing "a row-highlight rule colors only the matching cells, as in the browser's pivoted table"
      (is (= 2 (count (re-seq #"background-color"
                              (render-with {:type "single" :columns ["count"] :color "#ff0000"
                                            :operator ">" :value 2 :highlight_row true}))))))))

(deftest render-pin-map-resolves-columns-by-semantic-type-test
  (testing "render :pin_map finds lat/long columns by semantic type when the column settings aren't persisted"
    (fake/with-fake-routes (render.tu/fake-tile-routes #"https://.*tile\.openstreetmap\.org/.*")
      (let [card {:display :map :visualization_settings {}}
            data {:cols [{:name "latitude" :semantic_type :type/Latitude}
                         {:name "longitude" :semantic_type :type/Longitude}
                         {:name "state" :semantic_type :type/State}]
                  :rows [[37.7749 -122.4194 "CA"] [40.7128 -74.0060 "NY"]]}
            part (body/render :pin_map :inline "UTC" card nil data)]
        ;; should be a rendered image, NOT a degraded table
        (is (= :img (-> part :content second first)))))))

;;; --------------------------------------------- grid maps ---------------------------------------------

(def ^:private grid-map-card
  {:display :map :visualization_settings {}})

(def ^:private grid-map-cols
  "The UXW-5089 repro shape: Count grouped by binned Latitude, binned Longitude, and a third breakout.
  `ID` is a `:type/PK`, so [[metabase.channel.render.body/metric-col-index]] skips it and picks `count`."
  [{:name "LATITUDE"  :base_type :type/Float      :semantic_type :type/Latitude
    :binning_info {:binning_strategy :default :bin_width 1.0}}
   {:name "LONGITUDE" :base_type :type/Float      :semantic_type :type/Longitude
    :binning_info {:binning_strategy :default :bin_width 1.0}}
   {:name "ID"        :base_type :type/BigInteger :semantic_type :type/PK}
   {:name "count"     :base_type :type/BigInteger :semantic_type :type/Quantity}])

(defn- grid-map-cells
  "The cells the `:grid_map` render method hands to [[maps/render-grid-map]] for `rows`. Stubs the drawing
  layer so the assertions run without fetching basemap tiles."
  [rows]
  (let [captured (atom ::not-called)]
    (mt/with-dynamic-fn-redefs [maps/render-grid-map (fn [cells _opts]
                                                       (reset! captured cells)
                                                       (byte-array [0]))]
      (let [part (body/render :grid_map :inline "UTC" grid-map-card nil
                              {:cols grid-map-cols :rows rows})]
        (is (= :img (-> part :content second first))
            "should render a map image, not degrade to a table")))
    @captured))

(def ^:private grid-map-rows
  "Three rows in one lat/long bin and one row in another, as an extra breakout produces."
  [[37.0 -122.0 1 1]
   [37.0 -122.0 2 1]
   [37.0 -122.0 3 1]
   [40.0  -74.0 4 1]])

(deftest ^:parallel render-grid-map-folds-duplicate-bins-test
  (testing "rows sharing a lat/long bin fold into one cell with the summed metric"
    (let [cells (grid-map-cells grid-map-rows)]
      (is (= 2 (count cells))
          "four rows across two bins should draw two cells, not four overdrawn ones")
      (is (= #{{:lat 37.0 :lon -122.0 :lat-bin 1.0 :lon-bin 1.0 :metric 3}
               {:lat 40.0 :lon  -74.0 :lat-bin 1.0 :lon-bin 1.0 :metric 1}}
             (set cells))
          "the bin widths must survive the fold; render-grid-map derives its bounds from them"))))

(deftest ^:parallel render-grid-map-color-scale-spans-aggregated-range-test
  (testing "the metric range driving the color scale is the aggregated one"
    ;; render-grid-map takes its min/max from (keep :metric cells). Unfolded, every row's count is 1, so
    ;; mn and mx are both 1 and grid-color paints every cell the same mid-ramp color.
    (let [metrics (keep :metric (grid-map-cells grid-map-rows))]
      (is (= [1 3] [(apply min metrics) (apply max metrics)])))))

(deftest ^:parallel render-grid-map-keeps-distinct-bins-test
  (testing "bins that share only one coordinate stay separate"
    (let [cells (grid-map-cells [[37.0 -122.0 1 1]
                                 [37.0 -121.0 2 2]
                                 [38.0 -122.0 3 4]])]
      (is (= #{[37.0 -122.0 1] [37.0 -121.0 2] [38.0 -122.0 4]}
             (set (map (juxt :lat :lon :metric) cells)))))))

(deftest ^:parallel render-grid-map-nil-metric-test
  (testing "nil metrics are skipped rather than counted as zero, mirroring the frontend's sumMetric"
    (let [cells  (grid-map-cells [[37.0 -122.0 1 nil]
                                  [37.0 -122.0 2 5]
                                  [40.0  -74.0 3 nil]
                                  [40.0  -74.0 4 nil]])
          by-bin (into {} (map (juxt (juxt :lat :lon) :metric)) cells)]
      (is (= 2 (count cells))
          "a nil metric must not keep a row out of its bin's fold")
      (is (= 5 (get by-bin [37.0 -122.0]))
          "a nil alongside a number contributes nothing to the sum")
      (is (nil? (get by-bin [40.0 -74.0]))
          "all-nil stays nil; a 0 would drag the low end of the color scale down"))))
