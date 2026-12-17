(ns metabase.api.open-api-test
  (:require
   [clojure.test :refer :all]
   [metabase.api-routes.core :as routes]
   [metabase.api.macros :as api.macros]
   [metabase.api.open-api :as open-api]
   [metabase.config.core :as config]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

;;; definitions

(api.macros/defendpoint :get "/:id"
  "docstring"
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  {:id (str id)})

(api.macros/defendpoint :post "/:id"
  "docstring"
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   {:keys [value]} :- [:map {:closed true}
                       [:value ::lib.schema.common/non-blank-string]]]
  {:id    (str id)
   :value value})

(api.macros/defendpoint :post "/export"
  "docstring"
  [_route-params
   {:keys [collection settings]} :- [:map {:closed true}
                                     [:collection [:maybe (ms/QueryVectorOf ms/PositiveInt)]]
                                     [:settings   [:maybe ms/BooleanValue]]
                                     [:data-model ms/MaybeBooleanValue]]]
  {:collections collection :settings settings})

(api.macros/defendpoint :get "/rename"
  "this one renames query parameter trying to trick us (actually doesn't really trick us much anymore with defendpoint 2)"
  [_route-params
   {c :count} :- [:map {:closed true}
                  [:count {:optional true} ms/PositiveInt]]]
  {:count c})

(api.macros/defendpoint :put "/complex/:id"
  "More complex body schema"
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   {:keys [data]} :- [:map {:closed true}
                      [:data [:map {:closed true}
                              [:name {:optional true} [:maybe ::lib.schema.common/non-blank-string]]
                              [:dashcards (ms/maps-with-unique-key
                                           [:sequential [:map {:closed true}
                                                         [:id int?]
                                                         [:params {:optional true} [:maybe [:sequential [:map {:closed true}
                                                                                                         [:param_id ::lib.schema.common/non-blank-string]
                                                                                                         [:target  :string]]]]]]]
                                           :id)]]]]]
  {:id id :data data})

(api.macros/defendpoint :post "/:id/upload"
  "docstring"
  {:multipart true}
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   {:keys [file]} :- [:map {:closed true}
                      [:file (mu/with ms/File {:description "File to upload"})]]]
  {:id id :data file})

(deftest ^:parallel defendpoint->openapi-test
  (is (=? {:get
           {:parameters [{:in          :path
                          :name        "id"
                          :required    true
                          :description some?
                          :schema      {:type    :integer
                                        :minimum 1}}]}}
          (-> (open-api/open-api-spec (api.macros/ns-handler 'metabase.api.open-api-test) "")
              (get-in [:paths "/{id}"])))))

(deftest ^:parallel defendpoint->openapi-test-2
  (is (=? {:post
           {:parameters [{:in          :path
                          :name        "id"
                          :required    true
                          :description some?
                          :schema      {:type    :integer
                                        :minimum 1}}
                         {:in       :query
                          :name     "value"
                          :required true
                          :schema   {:$ref "#/components/schemas/metabase.lib.schema.common.non-blank-string"}}]}}
          (-> (open-api/open-api-spec (api.macros/ns-handler 'metabase.api.open-api-test) "")
              (get-in [:paths "/{id}"])))))

(deftest ^:parallel multipart-defendpoint->openapi-test
  ;; multipart defendpoint 2 isn't implemented yet, so this only tests defendpoint 1 (for now)
  (is (=? {:post
           {:parameters  [{:in          :path
                           :name        "id"
                           :required    true
                           :description some?
                           :schema      {:type    :integer
                                         :minimum 1}}]
            :requestBody {:content {"multipart/form-data"
                                    {:schema
                                     {:type       :object
                                      :properties {"file" {}}
                                      :required   ["file"]}}}}}}
          (-> (open-api/open-api-spec (api.macros/ns-handler 'metabase.api.open-api-test) "")
              (get-in [:paths "/{id}/upload"])))))

(deftest ^:parallel defendpoint->openapi-test-3
  (is (=? {:post
           {:parameters [{:in       :query
                          :name     "collection"
                          :required true
                          :schema   {:anyOf [{:type :array :items {:type :integer :minimum 1}}
                                             {:type :null}]}}
                         {:in       :query
                          :name     "settings"
                          :required true
                          :schema   {:anyOf [{:type :boolean} {:type :null}]}}
                         {:in       :query
                          :name     "data-model"
                          :required false
                          :schema   {:type :boolean}}]}}
          (-> (open-api/open-api-spec (api.macros/ns-handler 'metabase.api.open-api-test) "")
              (get-in [:paths "/export"])))))

(deftest ^:parallel defendpoint->openapi-renamed-parameters-test
  (is (=? {:get {:parameters [{:in       :query
                               :name     "count"
                               :required false
                               :schema   {:type :integer :minimum 1}}]}}
          (-> (open-api/open-api-spec (api.macros/ns-handler 'metabase.api.open-api-test) "")
              (get-in [:paths "/rename"])))))

(deftest ^:parallel defendpoint->openapi-complex-test
  (is (=? {:put
           {:summary "PUT /complex/{id}"
            :parameters
            [{:in          :path
              :name        "id"
              :required    true
              :schema      {:type :integer, :minimum 1}
              :description string?}]
            :requestBody
            {:content
             {"application/json"
              {:schema
               {:type     :object
                :required ["data"]
                :properties
                {"data"
                 {:type     :object
                  :required ["dashcards"]
                  :properties
                  {"name"      {:anyOf [{:$ref "#/components/schemas/metabase.lib.schema.common.non-blank-string"}
                                        {:type :null}]}
                   "dashcards" {:type :array
                                :description string?
                                :items       {:type       :object
                                              :required   ["id"]
                                              :properties {"id"     {:type :integer}
                                                           "params" {:anyOf [{:type  :array
                                                                              :items {:type       :object
                                                                                      :required   ["param_id" "target"]
                                                                                      :properties {"param_id" {}
                                                                                                   "target"   {}}}}
                                                                             {:type :null}]}}}}}}}}}}}}}
          (-> (open-api/open-api-spec (api.macros/ns-handler 'metabase.api.open-api-test) "")
              (get-in [:paths "/complex/{id}"])))))

(deftest ^:parallel openapi-object-test
  (is (=? {:paths      {"/{id}/upload" {:post {}}
                        "/{id}"        {:get  {}
                                        :post {}}}
           :components {:schemas {"metabase.lib.schema.common.non-blank-string" {:type :string, :minLength 1}}}}
          (open-api/open-api-spec (api.macros/ns-handler 'metabase.api.open-api-test) ""))))

(def ^:private root-open-api-result
  ;; Generating the full spec is immutable and expensive, so share one build across the root-spec tests.
  (delay
    (try
      {:spec (open-api/root-open-api-object #'routes/routes)}
      (catch clojure.lang.ExceptionInfo e
        {:error e}))))

(defn- root-open-api-spec []
  (let [{:keys [spec error]} @root-open-api-result]
    (if error
      (throw error)
      spec)))

(deftest ^:parallel openapi-all-routes
  (testing "Make sure we can successfully generate an OpenAPI spec for the entire API"
    (let [paths (:paths (root-open-api-spec))]
      (is (get-in paths ["/api/testing/restore/{name}" :post]))
      (is (true? (get-in paths ["/api/measure" :post :requestBody :required])))
      (is (not (get-in paths ["/api/action/{id}/execute" :post :requestBody :required])))
      (testing "Offset paging is documented on endpoints that use it"
        (doseq [[path method expected] [["/api/cache" :get #{"limit" "offset"}]
                                        ["/api/collection/root/items" :get #{"limit" "offset"}]
                                        ["/api/card/{id}/series" :get #{"limit"}]
                                        ["/api/cache" :put #{}]
                                        ["/api/dashboard/save" :post #{}]
                                        ["/api/collection/root/items/metadata" :get #{}]]]
          (testing (str method " " path)
            (let [operation (get-in paths [path method])
                  paging    (filter #(and (= :query (:in %)) (#{"limit" "offset"} (:name %)))
                                    (:parameters operation))]
              (is (some? operation))
              (is (= expected (set (map :name paging))))
              (is (every? #(and (= :integer (get-in % [:schema :type]))
                                (false? (:required %)))
                          paging)))))))))

(deftest direct-paging-reads-are-declared-test
  (when config/ee-available?
    (require 'metabase-enterprise.api-routes.routes))
  ;; Only check direct reads. Helpers can page on behalf of a handler, and request/paged? can reject paging.
  (doseq [nmspace (all-ns)
          [[method route] {:keys [form]}] (api.macros/ns-routes nmspace)
          param (into #{} (keep {'request/limit :limit, 'request/offset :offset})
                      (tree-seq coll? seq (:body form)))]
    (testing (str (ns-name nmspace) " " method " " route)
      (is (contains? (set (get-in form [:metadata :paging])) param)))))

(defn- undeclared-empty-schemas
  "The malli forms that make generating the OpenAPI spec of the root routes fail for compiling to a JSON Schema that
  accepts anything without saying so."
  []
  (when-let [e (:error @root-open-api-result)]
    (or (some (comp :forms ex-data) (take-while some? (iterate ex-cause e)))
        (throw e))))

(deftest ^:parallel openapi-no-undeclared-empty-schemas-test
  (testing "every endpoint schema that compiles to a JSON Schema accepting anything says so with :json-schema"
    (is (= nil (undeclared-empty-schemas)))))

(deftest ^:parallel openapi-info-version-test
  (testing "OpenAPI spec includes required info.version field (see #67748)"
    (let [spec (root-open-api-spec)]
      (is (= "3.1.0" (:openapi spec)))
      (is (= "Metabase API" (get-in spec [:info :title])))
      (is (= (:tag config/mb-version-info) (get-in spec [:info :version]))))))

(deftest ^:parallel get-core-fn!-test
  (is (= {:status 200, :headers {}, :body 12345}
         (->
          (api.macros/defendpoint :get "add/:a"
            "Adds id, qp-one, qp-two, and body."
            [{:keys [a]} :- [:map {:closed true} [:a :int]]
             {:keys [b c]} :- [:map {:closed true} [:b :int] [:c :int]]
             {:keys [d]} :- [:map {:closed true} [:d :int]]
             {{e :e} :headers} :- [:map {:closed true} [:headers [:map {:closed true} [:e :int]]]]]
            (+ a b c d e))
          (api.macros/call-core-fn
           {:a 5}                   ;; route params
           {:b 40 :c 300}           ;; query params
           {:d 2000}                ;; body
           {:headers {:e "10000"}}) ;; the entire ring request map
          ))))
