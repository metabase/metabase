(ns metabase.api-routes.routes-test
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [rewrite-clj.parser]
   [rewrite-clj.zip :as z]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :web-server :test-users))

(defn- find-map-keys [map-loc]
  (let [zloc (z/down map-loc)]
    (loop [ks [], zloc zloc]
      (if-not zloc
        ks
        (recur (conj ks (z/sexpr zloc))
               (-> zloc z/right z/right))))))

(defn- find-route-map-def [file]
  (-> file
      (z/find-next (fn [zloc]
                     (when (= (z/tag zloc) :list)
                       (let [first-child (z/down zloc)]
                         (when (= (z/sexpr first-child) 'def)
                           (let [next-child (z/right first-child)]
                             (= (z/sexpr next-child) 'route-map)))))))))

(defn- find-route-map [file]
  (-> file
      find-route-map-def
      z/down
      (z/find-next #(= (z/tag %) :map))))

(defn- check-routes-map []
  (let [zloc        (z/of-node (rewrite-clj.parser/parse-file-all "src/metabase/api_routes/routes.clj"))
        route-map   (find-route-map zloc)
        actual-keys (find-map-keys route-map)]
    (is (= (sort actual-keys)
           actual-keys))))

(deftest ^:parallel keep-routes-sorted-test
  (testing "route-map keys should be sorted"
    (check-routes-map)))

(deftest ^:parallel pulse-routes-are-gone-test
  (testing "every former /api/pulse route answers 404, to an admin and to a caller without a session"
    (doseq [[method path body] [[:get    "pulse"]
                                [:post   "pulse"                   {:name "x" :dashboard_id 1 :cards [] :channels []}]
                                [:get    "pulse/1"]
                                [:put    "pulse/1"                 {:name "x"}]
                                [:delete "pulse/1/subscription"]
                                [:get    "pulse/form_input"]
                                [:post   "pulse/test"              {:name "x" :dashboard_id 1 :cards [] :channels []}]
                                [:post   "pulse/unsubscribe"       {:hash "x" :email "a@b.com" :pulse-id 1}]
                                [:post   "pulse/unsubscribe/undo"  {:hash "x" :email "a@b.com" :pulse-id 1}]]
            credentials [(mt/user->credentials :crowberto) nil]]
      (testing (str method " /api/" path (when-not credentials " without a session"))
        ;; the body tells a missing route from a missing row, which is also a 404
        (is (= {:status 404, :body "API endpoint does not exist."}
               (select-keys (apply mt/client-full-response
                                   (concat (when credentials [credentials])
                                           [method path]
                                           (when body [body])))
                            [:status :body])))))))
