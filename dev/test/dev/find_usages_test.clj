(ns dev.find-usages-test
  (:require
   [clojure.java.io :as io]
   [clojure.java.shell :as sh]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [dev.find-usages :as find-usages]
   [dev.find-usages.changed :as changed]
   [dev.find-usages.index :as index])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

(def ^:private sources
  "A small backend with one link of each kind."
  {"src/metabase/birds/core.clj"
   ["(ns metabase.birds.core"
    "  (:require [metabase.birds.impl] [potemkin :as p]))"
    "(p/import-vars [metabase.birds.impl feed!])"]

   "src/metabase/birds/facade.clj"
   ["(ns metabase.birds.facade"
    "  (:require [metabase.birds.core :as birds] [potemkin :as p]))"
    "(p/import-fn birds/feed! feed-bird!)"]

   "src/metabase/birds/impl.clj"
   ["(ns metabase.birds.impl"
    "  (:require [metabase.events.core :as events] [metabase.util.malli.registry :as mr]"
    "            [methodical.core :as methodical] [toucan2.core :as t2]))"
    "(mr/def ::bird [:map [:wing-span :int]])"
    "(mr/def ::flock [:sequential ::bird])"
    "(defn- weigh [bird] (:weight bird))"
    "(defn feed! [bird]"
    "  (weigh bird)"
    "  (events/publish-event! :event/bird-feed {:object bird}))"
    "(doto :model/Bird (derive :hook/timestamped?))"
    "(t2/define-before-insert :model/Bird [bird] bird)"
    "(defmulti sing :species)"
    "(defmethod sing :robin [_] \"tweet\")"
    "(defn choir [birds] (map sing birds))"
    "(defprotocol Nest (lay [this]))"
    "(defrecord TreeNest [] Nest (lay [_] :egg))"
    "(defn season [nest] (lay nest))"
    "(methodical/defmethod t2/batched-hydrate [:model/Bird :is_fed] [_ _ birds] (map weigh birds))"
    "(doseq [species [:wren :tit]] (defmethod sing species [_] \"trill\"))"]

   "src/metabase/events/core.clj"
   ["(ns metabase.events.core (:require [methodical.core :as methodical]))"
    "(methodical/defmulti publish-event! (fn [topic _] topic))"
    "(defn derive! [child parent] [child parent])"]

   "src/metabase/birds/events.clj"
   ["(ns metabase.birds.events (:require [metabase.events.core :as events] [methodical.core :as methodical]))"
    "(events/derive! ::feeding :metabase/event)"
    "(events/derive! :event/bird-feed ::feeding)"
    "(defn- note [event] event)"
    "(methodical/defmethod events/publish-event! ::feeding [topic event] (note event))"
    "(defn republish! [topic] (events/publish-event! topic {}))"]

   "src/metabase/models/interface.clj"
   ["(ns metabase.models.interface (:require [toucan2.core :as t2]))"
    "(t2/define-before-update :hook/timestamped? [row] row)"]

   "src/metabase/birds/api.clj"
   ["(ns metabase.birds.api"
    "  (:require [metabase.birds.facade :as birds] [metabase.birds.impl :as impl]"
    "            [metabase.util.malli.registry :as mr] [toucan2.core :as t2]))"
    "(defn schema [] [:maybe ::impl/flock])"
    "(defn feed [id]"
    "  (let [bird (t2/select-one :model/Bird :id id)]"
    "    (t2/update! :model/Bird id {:fed true})"
    "    (birds/feed-bird! bird)))"
    "(defn fed [birds] (t2/hydrate birds :is_fed [:nest :eggs]))"
    "(defn- feather [x] x)"
    "(mr/def ::plumage [:map {:decode/normalize feather}])"
    "(defn plumage [] ::plumage)"
    "(defn late [] (requiring-resolve 'metabase.birds.impl/season))"]

   "test/metabase/birds/api_test.clj"
   ["(ns metabase.birds.api-test (:require [clojure.test :refer :all] [metabase.birds.api :as birds.api]))"
    "(deftest feed-test (is (birds.api/feed 1)))"]})

(defn- write-sources! [dir sources]
  (doseq [[path lines] sources]
    (io/make-parents (io/file dir path))
    (spit (io/file dir path) (str/join "\n" lines))))

(defn- do-with-checkout!
  "Calls `f` with a directory that has [[sources]] and the kondo config of this repository, whose hooks they need."
  [f]
  (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "find-usages-" (random-uuid)))]
    (try
      (write-sources! dir sources)
      (Files/createSymbolicLink (.toPath (io/file dir ".clj-kondo"))
                                (.toPath (.getAbsoluteFile (io/file ".clj-kondo")))
                                (make-array FileAttribute 0))
      (f (str dir))
      (finally
        (sh/sh "rm" "-r" (str dir))))))

(defn- do-with-index! [f]
  (do-with-checkout! #(f (#'index/build %))))

(defn- summary
  "The hop, the kind and the place of each of `places`, with the var or the line of code that each is in."
  [places]
  (into #{} (map (juxt :hop :kind :in)) places))

(deftest var-usages-test
  (do-with-index!
   (fn [index]
     (are [v expected] (= expected (summary (find-usages/var-usages index v nil)))
       "metabase.birds.impl/weigh"
       #{[1 :use "metabase.birds.impl/feed!"]
         [1 :use "(methodical/defmethod t2/batched-hydrate [:model/Bird :is_fed] [_ _ birds] (map weigh birds))"]
         [2 :hydrate "metabase.birds.api/fed"]
         [2 :use "metabase.birds.api/feed"]
         [3 :use "metabase.birds.api-test/feed-test"]}

       "metabase.birds.facade/feed-bird!"
       #{[1 :use "metabase.birds.api/feed"]
         [2 :use "metabase.birds.api-test/feed-test"]}

       "metabase.birds.impl/sing"
       #{[1 :method "(defmethod sing :robin [_] \"tweet\")"]
         [1 :method "(doseq [species [:wren :tit]] (defmethod sing species [_] \"trill\"))"]
         [1 :use "metabase.birds.impl/choir"]}

       "metabase.birds.impl/season"
       #{[1 :quoted "metabase.birds.api/late"]}

       "metabase.birds.events/note"
       #{[1 :use "(methodical/defmethod events/publish-event! ::feeding [topic event] (note event))"]
         [2 :publish "metabase.birds.impl/feed!"]
         [3 :use "metabase.birds.api/feed"]
         [4 :use "metabase.birds.api-test/feed-test"]}

       "metabase.birds.api/feather"
       #{[1 :use "(mr/def ::plumage [:map {:decode/normalize feather}])"]
         [2 :use "metabase.birds.api/plumage"]}

       "metabase.birds.impl/no-such-var"
       #{})
     (testing "a protocol and its method both have the implementations"
       (doseq [v ["metabase.birds.impl/Nest" "metabase.birds.impl/lay"]]
         (is (some #(= [1 :implement] (take 2 %)) (summary (find-usages/var-usages index v nil)))))
       (is (contains? (summary (find-usages/var-usages index "metabase.birds.impl/lay" nil))
                      [1 :use "metabase.birds.impl/season"])))
     (testing "`hops` limits how far it goes"
       (is (= #{1 2} (into #{} (map :hop) (find-usages/var-usages index "metabase.birds.impl/weigh" 2))))))))

(deftest model-usages-test
  (do-with-index!
   (fn [index]
     (is (= #{[1 :read "metabase.birds.api/feed"]
              [1 :write "metabase.birds.api/feed"]
              [1 :hook "(t2/define-before-insert :model/Bird [bird] bird)"]
              [1 :method "(methodical/defmethod t2/batched-hydrate [:model/Bird :is_fed] [_ _ birds] (map weigh birds))"]
              [1 :hook "(t2/define-before-update :hook/timestamped? [row] row)"]
              [1 :other "(doto :model/Bird (derive :hook/timestamped?))"]}
            (summary (find-usages/model-usages index "model/Bird")))))))

(deftest event-usages-test
  (do-with-index!
   (fn [index]
     (is (= #{[1 :publish "metabase.birds.impl/feed!"]
              [1 :derive "(events/derive! :event/bird-feed ::feeding)"]
              [1 :handle "(methodical/defmethod events/publish-event! ::feeding [topic event] (note event))"]
              [1 :maybe "metabase.birds.events/republish!"]}
            (summary (find-usages/event-usages index "event/bird-feed")))))))

(deftest schema-usages-test
  (do-with-index!
   (fn [index]
     (is (= #{[1 :define "(mr/def ::bird [:map [:wing-span :int]])"]
              [1 :use "(mr/def ::flock [:sequential ::bird])"]
              [2 :use "metabase.birds.api/schema"]}
            (summary (find-usages/schema-usages index "metabase.birds.impl/bird" nil)))))))

(deftest hydration-usages-test
  (do-with-index!
   (fn [index]
     (is (= #{[1 :define "(methodical/defmethod t2/batched-hydrate [:model/Bird :is_fed] [_ _ birds] (map weigh birds))"]
              [1 :hydrate "metabase.birds.api/fed"]}
            (summary (find-usages/hydration-usages index "is_fed" nil)))))))

(deftest several-names-test
  (with-redefs [index/load-index! (constantly {:forms [{:file "src/a.clj", :names ["a/b"], :label "(defn b"}]
                                               :exports {}
                                               :uses  {"a/x" [[0 3 :use]], "a/y" [[0 4 :use]]}})
                shutdown-agents   (constantly nil)]
    (testing "each name gets a section of its own"
      (is (= ["# a/x" "1\tuse\tsrc/a.clj:3\ta/b\ta/x" "# a/y" "1\tuse\tsrc/a.clj:4\ta/b\ta/y"]
             (str/split-lines (with-out-str (find-usages/var! {:names ["a/x" "a/y"]}))))))
    (testing "a name of another kind is refused"
      (is (thrown-with-msg? Exception #"is not a var" (find-usages/var! {:names [":model/Card"]}))))))

(defn- git! [dir & args]
  (let [{:keys [exit err]} (apply sh/sh "git" "-C" dir "-c" "user.name=Test User" "-c" "user.email=user@example.com"
                                  "-c" "core.hooksPath=/dev/null" "-c" "commit.gpgsign=false" args)]
    (assert (zero? exit) err)))

(deftest changed-names-test
  (do-with-checkout!
   (fn [dir]
     (git! dir "init" "-q" "-b" "master")
     (git! dir "add" "src" "test")
     (git! dir "commit" "-q" "-m" "Birds")
     (let [changed-by (fn [edits]
                        (git! dir "checkout" "-q" "master")
                        (write-sources! dir (merge-with (fn [lines edit] (edit lines)) (select-keys sources (keys edits)) edits))
                        (git! dir "checkout" "-q" "--detach")
                        (git! dir "commit" "-q" "--allow-empty" "-a" "-m" "Change birds")
                        (into {} (remove (comp empty? val))
                              (changed/changed-names {:dir dir, :before "master", :after "HEAD"})))
           impl       "src/metabase/birds/impl.clj"
           edit       (fn [from to] (partial mapv #(str/replace % from to)))]
       (testing "nothing"
         (is (= {} (changed-by {}))))
       (testing "a function"
         (is (= {:vars #{"metabase.birds.impl/weigh"}}
                (changed-by {impl (edit "(:weight bird)" "(:mass bird)")}))))
       (testing "a function that is renamed has both names"
         (is (= {:vars #{"metabase.birds.impl/season" "metabase.birds.impl/time-of-year"}}
                (changed-by {impl (edit "defn season" "defn time-of-year")}))))
       (testing "a method stands for its multimethod"
         (is (= {:vars #{"metabase.birds.impl/sing"}}
                (changed-by {impl (edit "tweet" "chirp")}))))
       (testing "what is around several methods stands for their multimethod"
         (is (= {:vars #{"metabase.birds.impl/sing"}}
                (changed-by {impl (edit ":wren" ":lark")}))))
       (testing "a re-export has the name that it gives"
         (is (= {:vars #{"metabase.birds.core/feed!" "metabase.birds.core/season"}}
                (changed-by {"src/metabase/birds/core.clj" (edit "impl feed!]" "impl season]")}))))
       (testing "a handler stands for the event that it handles"
         (is (= {:events #{":event/bird-feed"}}
                (changed-by {"src/metabase/birds/events.clj" (edit "(note event)" "(note [event])")}))))
       (testing "a hydration method stands for its key"
         (is (= {:models #{":model/Bird"}, :hydrations #{":is_fed"}}
                (changed-by {impl (edit "(map weigh birds)" "(mapv weigh birds)")}))))
       (testing "a hook stands for its model"
         (is (= {:models #{":model/Bird"}}
                (changed-by {impl (edit "[bird] bird)" "[bird] (assoc bird :fed false))")}))))
       (testing "a schema"
         (is (= {:schemas #{":metabase.birds.impl/bird"}}
                (changed-by {impl (edit ":int" "number?")}))))
       (testing "what an event carries"
         (is (= {:vars #{"metabase.birds.impl/feed!"}, :events #{":event/bird-feed"}}
                (changed-by {impl (edit "{:object bird}" "{:bird bird}")}))))
       (testing "a test is left out"
         (is (= {} (changed-by {"test/metabase/birds/api_test.clj" (edit "feed 1" "feed 2")}))))))))
