(ns ^:synchronized metabase-enterprise.custom-viz-plugin.render-test
  "Tests for custom viz integration in the render pipeline (card type detection and static viz)."
  (:require
   [clojure.test :refer :all]
   [metabase.channel.render.body :as body]
   [metabase.channel.render.card :as card]
   [metabase.channel.render.js.svg :as js.svg]
   [metabase.channel.render.util :as render.util]
   [metabase.custom-viz-plugin.core :as custom-viz-plugin]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(use-fixtures :each
  (fn [thunk]
    (mt/with-temporary-setting-values [csp-img-enabled true
                                       custom-viz-enabled true]
      (thunk))))

;;; ------------------------------------------------ Display Type Detection ------------------------------------------------

(deftest custom-viz-display?-test
  (testing "recognizes custom: prefixed display types"
    (is (true? (render.util/custom-viz-display? :custom:heatmap)))
    (is (true? (render.util/custom-viz-display? "custom:heatmap"))))
  (testing "rejects non-custom display types"
    (is (false? (render.util/custom-viz-display? :table)))
    (is (false? (render.util/custom-viz-display? :bar)))
    (is (false? (render.util/custom-viz-display? "line"))))
  (testing "handles nil"
    (is (false? (render.util/custom-viz-display? nil)))))

(deftest custom-viz-identifier-test
  (testing "returns nil when feature is not enabled"
    (mt/with-premium-features #{}
      (is (nil? (render.util/custom-viz-identifier :custom:heatmap)))))
  (testing "returns identifier when feature is enabled"
    (mt/with-premium-features #{:custom-viz}
      (is (= "heatmap" (render.util/custom-viz-identifier :custom:heatmap)))
      (is (= "my-chart" (render.util/custom-viz-identifier "custom:my-chart")))))
  (testing "returns nil for non-custom display types"
    (mt/with-premium-features #{:custom-viz}
      (is (nil? (render.util/custom-viz-identifier :table)))
      (is (nil? (render.util/custom-viz-identifier nil))))))

;;; ------------------------------------------------ Chart Type Detection ------------------------------------------------

(deftest detect-pulse-chart-type-custom-viz-test
  (mt/with-premium-features #{:custom-viz}
    (let [multi-col-data {:cols [{:name "x"} {:name "y"}] :rows [[1 2] [3 4]]}]
      (testing "custom viz without a registered plugin falls back to :table"
        (let [card {:display :custom:nonexistent}]
          (is (= :table
                 (card/detect-pulse-chart-type card nil multi-col-data)))))
      (testing "custom viz with registered plugin but no bundle falls back to :table"
        (mt/with-temp [:model/CustomVizPlugin _ {:identifier   "no-bundle"
                                                 :display_name "No Bundle"
                                                 :status       :active
                                                 :enabled      true}]
          (let [card {:display :custom:no-bundle}]
            (is (= :table
                   (card/detect-pulse-chart-type card nil multi-col-data))))))
      (testing "disabled custom viz plugin falls back to :table"
        (mt/with-temp [:model/CustomVizPlugin _ {:identifier   "disabled-chart"
                                                 :display_name "Disabled"
                                                 :status       :active
                                                 :enabled      false}]
          (let [card {:display :custom:disabled-chart}]
            (is (= :table
                   (card/detect-pulse-chart-type card nil multi-col-data))))))
      (testing "custom viz with registered plugin and bundle falls back to :table when :custom-viz feature is disabled"
        (mt/with-temp [:model/CustomVizPlugin _ {:identifier   "feature-off"
                                                 :display_name "Feature Off"
                                                 :status       :active
                                                 :enabled      true
                                                 :bundle_hash  "abc"}]
          (mt/with-premium-features #{}
            (let [card {:display :custom:feature-off}]
              (is (= :table
                     (card/detect-pulse-chart-type card nil multi-col-data)))))))
      (testing "custom viz with registered plugin and bundle resolves to :javascript_visualization"
        (mt/with-temp [:model/CustomVizPlugin _ {:identifier   "has-bundle"
                                                 :display_name "Has Bundle"
                                                 :status       :active
                                                 :enabled      true
                                                 :bundle_hash  "abc"}]
          (let [card {:display :custom:has-bundle}]
            (is (= :javascript_visualization
                   (card/detect-pulse-chart-type card nil multi-col-data))))))
      (testing "custom viz with no result rows renders the standard :empty state, not the JS path"
        (mt/with-temp [:model/CustomVizPlugin _ {:identifier   "empty-rows"
                                                 :display_name "Empty Rows"
                                                 :status       :active
                                                 :enabled      true
                                                 :bundle_hash  "abc"}]
          (let [card {:display :custom:empty-rows}]
            (is (= :empty
                   (card/detect-pulse-chart-type card nil {:cols [{:name "x"} {:name "y"}] :rows []}))))))
      (testing "dev-only custom viz (dev_bundle_url, no uploaded bundle) resolves to :javascript_visualization"
        (mt/with-temp [:model/CustomVizPlugin _ {:identifier     "dev-only"
                                                 :display_name   "Dev Only"
                                                 :status         :active
                                                 :enabled        true
                                                 :dev_bundle_url "http://localhost:9876"}]
          (let [card {:display :custom:dev-only}]
            (is (= :javascript_visualization
                   (card/detect-pulse-chart-type card nil multi-col-data))))))
      (testing "a one-row, one-column custom viz is still a custom viz, not a :scalar"
        (mt/with-temp [:model/CustomVizPlugin _ {:identifier   "single-value"
                                                 :display_name "Single Value"
                                                 :status       :active
                                                 :enabled      true
                                                 :bundle_hash  "abc"}]
          (let [card {:display :custom:single-value}]
            (is (= :javascript_visualization
                   (card/detect-pulse-chart-type card nil {:cols [{:name "x"}] :rows [[1]]})))))))))

;;; ------------------------------------------------ javascript_visualization rendering ------------------------------------------------

(deftest inactive-custom-viz-falls-back-to-table-test
  (mt/with-premium-features #{:custom-viz}
    (doseq [status [:error :pending]]
      (testing (str "an enabled plugin with status " status " cannot render statically")
        (mt/with-temp [:model/CustomVizPlugin _ {:identifier   "inactive-chart"
                                                 :display_name "Inactive Chart"
                                                 :status       status
                                                 :enabled      true
                                                 :bundle_hash  "abc"}]
          (let [card {:display :custom:inactive-chart}
                data {:cols [{:name "x"} {:name "y"}] :rows [[1 2]]}]
            (is (= :table (card/detect-pulse-chart-type card nil data)))
            (mt/with-dynamic-fn-redefs [custom-viz-plugin/resolve-bundle
                                        (fn [_]
                                          (is false "Inactive plugins must not resolve their bundles")
                                          {:content "function(){}" :hash "abc"})]
              (is (nil? (body/custom-viz-bundles card))))))))))

(deftest custom-viz-empty-content-falls-back-to-table-test
  (mt/with-premium-features #{:custom-viz}
    (testing "when custom viz returns empty content, falls back to table rendering"
      (let [card {:display :custom:empty-viz :id 1}
            data {:cols [{:name "x" :display_name "X" :base_type :type/Integer}
                         {:name "y" :display_name "Y" :base_type :type/Integer}]
                  :rows [[1 2]]}
            table-result (body/render :table :inline "UTC" card nil data)]
        (binding [js.svg/*javascript-visualization*
                  (fn [_cards _viz-settings _custom-bundles]
                    {:type :svg :content ""})]
          (let [result (body/render :javascript_visualization :inline "UTC" card nil data)]
            (is (= (:content table-result) (:content result)))))))))

(deftest custom-viz-html-content-falls-back-to-table-test
  (mt/with-premium-features #{:custom-viz}
    (testing "custom viz HTML output never reaches the rendered card; it falls back to table rendering"
      (let [card         {:display :custom:html-viz :id 1}
            data         {:cols [{:name "x" :display_name "X" :base_type :type/Integer}
                                 {:name "y" :display_name "Y" :base_type :type/Integer}]
                          :rows [[1 2]]}
            table-result (body/render :table :inline "UTC" card nil data)]
        (binding [js.svg/*javascript-visualization*
                  (fn [_cards _viz-settings _custom-bundles]
                    {:type :html :content "<div><img src=\"https://example.com/?d=1\"></div>"})]
          (let [result (body/render :javascript_visualization :inline "UTC" card nil data)]
            (is (= (:content table-result) (:content result)))))))))

;;; ------------------------------------------------ svg element budget ------------------------------------------------

(def ^:private deep-use-plugin-source
  "A plugin bundle whose static component returns a few hundred bytes of svg that, through nested `<use>`s, expands
  to ~2^30 elements. It builds the element the way a React 19 plugin's compiled JSX does, as the plugin brings no
  React of its own here."
  (str "globalThis.__customVizPlugin__ = function () {"
       "  var defs = '<rect id=\"a0\" width=\"1\" height=\"1\"/>';"
       "  for (var i = 1; i < 30; i++) {"
       "    defs += '<g id=\"a' + i + '\"><use xlink:href=\"#a' + (i - 1) + '\"/><use xlink:href=\"#a' + (i - 1) + '\"/></g>';"
       "  }"
       "  var svg = {$$typeof: Symbol.for('react.transitional.element'), type: 'svg', key: null, ref: null,"
       "             props: {xmlns: 'http://www.w3.org/2000/svg', xmlnsXlink: 'http://www.w3.org/1999/xlink',"
       "                     width: 10, height: 10,"
       "                     dangerouslySetInnerHTML: {__html: '<defs>' + defs + '</defs><use xlink:href=\"#a29\"/>'}}};"
       "  return {"
       "    getName: function () { return 'deep-use'; },"
       "    checkRenderable: function () {},"
       "    settings: {},"
       "    VisualizationComponent: function () { return null; },"
       "    StaticVisualizationComponent: function () { return svg; }"
       "  };"
       "};"))

(deftest custom-viz-svg-over-element-budget-is-refused-test
  (mt/with-premium-features #{:custom-viz}
    (mt/with-temp [:model/CustomVizPlugin _ {:identifier   "deep-use"
                                             :display_name "Deep Use"
                                             :status       :active
                                             :enabled      true}]
      (let [card {:display :custom:deep-use :id 1}
            data {:cols [{:name "x" :display_name "X" :base_type :type/Integer}] :rows [[1]]}]
        (mt/with-dynamic-fn-redefs [custom-viz-plugin/resolve-bundle (constantly {:content deep-use-plugin-source
                                                                                  :hash    "abc"})]
          (testing "the plugin's svg, rendered in the isolate, is refused before it reaches Batik"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"expands to more than"
                                  (body/render :javascript_visualization :inline "UTC" card nil data))))
          (testing "a render result that doesn't say it is builtin is held to the budget"
            (let [render js.svg/*javascript-visualization*]
              (binding [js.svg/*javascript-visualization* (fn [& args]
                                                            (dissoc (apply render args) :builtin?))]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"expands to more than"
                                      (body/render :javascript_visualization :inline "UTC" card nil data)))))))))))

;;; ------------------------------------------------ javascript-visualization receives custom bundles ------------------------------------------------

(defn- render-and-capture-bundles
  "Render `card` through the `:javascript_visualization` path and return the custom bundles handed to
   `*javascript-visualization*`."
  [card]
  (let [received-bundles (atom ::not-called)]
    (binding [js.svg/*javascript-visualization*
              (fn [_cards _viz-settings custom-bundles]
                (reset! received-bundles custom-bundles)
                {:type :html :content "<div>test</div>"})]
      (body/render :javascript_visualization :inline "UTC" card nil
                   {:cols [{:name "x" :display_name "X" :base_type :type/Integer}] :rows [[1]]})
      @received-bundles)))

(deftest javascript-visualization-custom-bundles-test
  (mt/with-premium-features #{:custom-viz}
    (testing "non-custom display types pass no custom bundles"
      (is (nil? (render-and-capture-bundles {:display :bar :id 1}))))
    (testing "an unregistered custom display passes no custom bundles"
      (is (nil? (render-and-capture-bundles {:display :custom:nonexistent :id 1}))))
    (mt/with-temp [:model/CustomVizPlugin {plugin-id :id} {:identifier   "wired-through"
                                                           :display_name "Wired Through"
                                                           :status       :active
                                                           :enabled      true}]
      (let [card {:display :custom:wired-through :id 1}]
        (testing "a plugin without a resolvable bundle passes no custom bundles"
          (mt/with-dynamic-fn-redefs [custom-viz-plugin/resolve-bundle (constantly nil)]
            (is (nil? (render-and-capture-bundles card)))))
        (testing "a plugin with a resolvable bundle passes it through with identifier, plugin id and source"
          (mt/with-dynamic-fn-redefs [custom-viz-plugin/resolve-bundle (constantly {:content "function(){}" :hash "abc"})]
            (is (= [{:identifier "wired-through" :plugin-id plugin-id :source "function(){}"}]
                   (render-and-capture-bundles card)))))))))
