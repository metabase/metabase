(ns dev.find-usages-test
  (:require
   [clojure.java.io :as io]
   [clojure.java.shell :as sh]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [dev.find-usages :as find-usages]
   [dev.find-usages.changed :as changed]
   [dev.find-usages.index :as index])
  (:import
   (java.io StringWriter)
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
    "(defn- hatch [bird] bird)"
    "(t2/define-before-insert :model/Bird [bird] (hatch bird))"
    "(defn- nest-table [] :bird)"
    "(methodical/defmethod t2/table-name :model/Bird [_] (nest-table))"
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
    "(defn- touch [row] row)"
    "(t2/define-before-update :hook/timestamped? [row] (touch row))"]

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
    "(derive :is_fed ::happy)"
    "(defmulti mood identity)"
    "(defmethod mood ::happy [_] \"merry\")"
    "(defn late [] (requiring-resolve 'metabase.birds.impl/season))"]

   "test/metabase/birds/api_test.clj"
   ["(ns metabase.birds.api-test (:require [clojure.test :refer :all] [metabase.birds.api :as birds.api]))"
    "(deftest feed-test (is (birds.api/feed 1)))"]})

(defn- write-sources! [dir sources]
  (doseq [[path lines] sources]
    (io/make-parents (io/file dir path))
    (spit (io/file dir path) (str/join "\n" lines))))

(defn- git! [dir & args]
  (let [{:keys [exit err]} (apply sh/sh "git" "-C" dir "-c" "user.name=Test User" "-c" "user.email=user@example.com"
                                  "-c" "core.hooksPath=/dev/null" "-c" "commit.gpgsign=false" args)]
    (assert (zero? exit) err)))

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

(defn- do-with-graph! [f]
  (do-with-checkout! #(f (find-usages/graph (index/index %)))))

(def ^:private is-fed-method
  "(methodical/defmethod t2/batched-hydrate [:model/Bird :is_fed] [_ _ birds] (map weigh birds))")

(defn- summary
  "The hop, the kind and the place of each of `places`, with the var or the line of code that each is in."
  [places]
  (into #{} (map (juxt :hop :kind :in)) places))

(defn- places-from [graph & names]
  (summary (find-usages/usages graph names nil)))

(deftest var-usages-test
  (do-with-graph!
   (fn [graph]
     (are [v expected] (= expected (places-from graph v))
       "metabase.birds.impl/weigh"
       #{[1 :use "metabase.birds.impl/feed!"]
         [1 :use is-fed-method]
         [2 :hydrate "metabase.birds.api/fed"]
         [2 :use "metabase.birds.api/feed"]
         [2 :handle "(methodical/defmethod events/publish-event! ::feeding [topic event] (note event))"]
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
         (is (some #(= [1 :implement] (take 2 %)) (places-from graph v))))
       (is (contains? (places-from graph "metabase.birds.impl/lay")
                      [1 :use "metabase.birds.impl/season"])))
     (testing "`hops` limits how far it goes"
       (is (= #{1 2} (into #{} (map :hop) (find-usages/usages graph ["metabase.birds.impl/weigh"] 2))))))))

(def ^:private bird-usages
  #{[1 :read "metabase.birds.api/feed"]
    [1 :write "metabase.birds.api/feed"]
    [1 :hook "(t2/define-before-insert :model/Bird [bird] (hatch bird))"]
    [1 :method is-fed-method]
    [1 :method "(methodical/defmethod t2/table-name :model/Bird [_] (nest-table))"]
    [1 :hook "(t2/define-before-update :hook/timestamped? [row] (touch row))"]
    [1 :derive "(doto :model/Bird (derive :hook/timestamped?))"]
    [2 :use "metabase.birds.api-test/feed-test"]})

(deftest model-usages-test
  (do-with-graph!
   (fn [graph]
     (is (= bird-usages (places-from graph ":model/Bird")))
     (testing "what a hook, a hook of a trait, or a method of Toucan calls leads to what uses the model"
       (doseq [v ["metabase.birds.impl/hatch" "metabase.models.interface/touch" "metabase.birds.impl/nest-table"]]
         (is (set/subset? #{[2 :read "metabase.birds.api/feed"]
                            [2 :write "metabase.birds.api/feed"]
                            [3 :use "metabase.birds.api-test/feed-test"]}
                          (places-from graph v))))))))

(deftest event-usages-test
  (do-with-graph!
   (fn [graph]
     (is (= #{[1 :publish "metabase.birds.impl/feed!"]
              [1 :derive "(events/derive! :event/bird-feed ::feeding)"]
              [1 :handle "(methodical/defmethod events/publish-event! ::feeding [topic event] (note event))"]
              [1 :maybe "metabase.birds.events/republish!"]
              [2 :use "metabase.birds.api/feed"]
              [3 :use "metabase.birds.api-test/feed-test"]}
            (places-from graph ":event/bird-feed"))))))

(deftest schema-usages-test
  (do-with-graph!
   (fn [graph]
     (is (= #{[1 :define "(mr/def ::bird [:map [:wing-span :int]])"]
              [1 :use "(mr/def ::flock [:sequential ::bird])"]
              [2 :use "metabase.birds.api/schema"]}
            (places-from graph ":metabase.birds.impl/bird"))))))

(deftest hydration-usages-test
  (do-with-graph!
   (fn [graph]
     (is (= #{[1 :define is-fed-method]
              [1 :hydrate "metabase.birds.api/fed"]}
            (places-from graph ":is_fed"))))))

(deftest several-names-test
  (do-with-graph!
   (fn [graph]
     (testing "a place that several names lead to is at its distance from the nearest"
       (is (= (-> bird-usages
                  (disj [2 :use "metabase.birds.api-test/feed-test"])
                  (conj [1 :use "metabase.birds.api-test/feed-test"]))
              (places-from graph ":model/Bird" "metabase.birds.api/feed")))))))

(deftest print-usages-test
  (do-with-checkout!
   (fn [dir]
     (let [printed (fn [& names]
                     (let [err (StringWriter.)]
                       {:out (binding [*err* err] (with-out-str (find-usages/print-usages {:dir dir, :names names})))
                        :err (str err)}))]
       (git! dir "init" "-q")
       (testing "it never makes an index"
         (is (thrown-with-msg? Exception #"Run ./bin/mage index-usages first" (printed ":is_fed"))))
       (with-out-str (index/write! {:dir dir}))
       (testing "it prints a line for each place"
         (is (= {:out "1\tquoted\tsrc/metabase/birds/api.clj:16\tmetabase.birds.api/late\tmetabase.birds.impl/season\n"
                 :err ""}
                (printed "metabase.birds.impl/season"))))
       (testing "it names what nothing uses"
         (let [{:keys [out err]} (printed ":model/Brid")]
           (is (= "" out))
           (is (str/starts-with? err "Nothing uses :model/Brid."))))
       (testing "it refuses a name that is not full"
         (is (thrown-with-msg? Exception #"is not a full name" (printed "season"))))
       (testing "it says when the source has changed"
         (spit (io/file dir "src/metabase/birds/api.clj") "\n" :append true)
         (let [{:keys [out err]} (printed "metabase.birds.impl/season")]
           (is (str/starts-with? out "1\tquoted"))
           (is (str/starts-with? err "The source has changed since the index was written."))))))))

(deftest changed-names-test
  (do-with-checkout!
   (fn [dir]
     (git! dir "init" "-q" "-b" "master")
     (git! dir "add" "src" "test")
     (git! dir "commit" "-q" "-m" "Birds")
     (let [changed-by (fn [edits]
                        (git! dir "checkout" "-q" "master")
                        (write-sources! dir (into {} (for [[file edit] edits] [file (edit (sources file))])))
                        (git! dir "checkout" "-q" "--detach")
                        (git! dir "commit" "-q" "--allow-empty" "-a" "-m" "Change birds")
                        (changed/changed-names {:dir dir, :before "master", :after "HEAD"}))
           impl       "src/metabase/birds/impl.clj"
           edit       (fn [from to] (partial mapv #(str/replace % from to)))]
       (testing "nothing"
         (is (= #{} (changed-by {}))))
       (testing "a function"
         (is (= #{"metabase.birds.impl/weigh"}
                (changed-by {impl (edit "(:weight bird)" "(:mass bird)")}))))
       (testing "a function that is renamed has both names"
         (is (= #{"metabase.birds.impl/season" "metabase.birds.impl/time-of-year"}
                (changed-by {impl (edit "defn season" "defn time-of-year")}))))
       (testing "a method stands for its multimethod"
         (is (= #{"metabase.birds.impl/sing"}
                (changed-by {impl (edit "tweet" "chirp")}))))
       (testing "what is around several methods stands for their multimethod"
         (is (= #{"metabase.birds.impl/sing"}
                (changed-by {impl (edit ":wren" ":lark")}))))
       (testing "a re-export has the name that it gives"
         (is (= #{"metabase.birds.core/feed!" "metabase.birds.core/season"}
                (changed-by {"src/metabase/birds/core.clj" (edit "impl feed!]" "impl season]")}))))
       (testing "a handler stands for the event that it handles"
         (is (= #{":event/bird-feed"}
                (changed-by {"src/metabase/birds/events.clj" (edit "(note event)" "(note [event])")}))))
       (testing "a hydration method stands for its key"
         (is (= #{":model/Bird" ":is_fed"}
                (changed-by {impl (edit "(map weigh birds)" "(mapv weigh birds)")}))))
       (testing "a hook stands for its model"
         (is (= #{":model/Bird"}
                (changed-by {impl (edit "[bird] (hatch bird))" "[bird] (hatch (assoc bird :fed false)))")}))))
       (testing "a model that is written is named, and one that is only read is not"
         (is (= #{"metabase.birds.api/feed" ":model/Bird"}
                (changed-by {"src/metabase/birds/api.clj" (edit "{:fed true}" "{:fed false}")})))
         (is (= #{"metabase.birds.api/feed"}
                (changed-by {"src/metabase/birds/api.clj" (edit ":id id)]" ":id (inc id))]")}))))
       (testing "a schema"
         (is (= #{":metabase.birds.impl/bird"}
                (changed-by {impl (edit ":int" "number?")}))))
       (testing "what an event carries"
         (is (= #{"metabase.birds.impl/feed!" ":event/bird-feed"}
                (changed-by {impl (edit "{:object bird}" "{:bird bird}")}))))
       (testing "a test is left out"
         (is (= #{} (changed-by {"test/metabase/birds/api_test.clj" (edit "feed 1" "feed 2")}))))))))
