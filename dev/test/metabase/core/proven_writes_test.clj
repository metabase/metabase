(ns metabase.core.proven-writes-test
  "Fails when production code can write a proven model without a sealed value."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [dev.proven-writes :as proven-writes]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(deftest every-write-is-proven-test
  (let [problems (proven-writes/problems ["src" "enterprise/backend/src"])]
    ;; compared by count, so that a failure prints the messages once, readably
    (is (= 0 (count problems))
        (str/join "\n\n" problems))))

(def ^:private requires
  "(:require [honey.sql.helpers :as sql.helpers]
             [metabase.api.macros :as api.macros]
             [metabase.util.recognitum :as u.rec]
             [metabase.util.recognitum.toucan :as u.rec.toucan]
             [methodical.core :as methodical]
             [potemkin :as p]
             [sample.db :as db]
             [sample.model :as model]
             [toucan2.core :as t2])")

(def ^:private proven-model
  "(u.rec.toucan/proven-model! :model/Note)")

(def ^:private sample
  "A proven model and an unproven one, and the functions that write them. Each function with a name that starts with
  `unproven` writes the proven one without a sealed value."
  {"sample.core"
   "(p/import-vars [db insert-note!])"

   "sample.db"
   "(defn insert-note! [row] (t2/insert! :model/Note row))
    (defn insert-row! [model row] (t2/insert! model row))
    (defn insert-any! [model row] (insert-row! model row))
    (defn unproven-raw! [row] (t2/insert! :model/Note row))"

   "sample.model"
   "(methodical/defmethod t2/table-name :model/Note [_model] :note)
    (def models [:model/Note])
    (defn create-note! [note]
      (u.rec/with-proven-write [:model/Note] Note [note] (db/insert-note! note)))
    (defn create-notes! [notes]
      (u.rec/with-proven-write models Note notes (run! db/insert-note! notes) (db/insert-any! :model/Note {})))
    (declare insert-tree!)
    (defn insert-children! [note] (run! insert-tree! (:children note)))
    (defn insert-tree! [note] (db/insert-note! note) (insert-children! note))
    (defn create-tree! [note]
      (u.rec/with-proven-write models Note [note] (insert-tree! note)))
    (defn create-excepted-note! [row]
      (u.rec/with-unproven-write [:model/Note] \"a named exception\" (db/insert-note! row)))
    (defn create-memo! [memo] (t2/insert! :model/Memo memo) (t2/select :model/Note))"

   "sample.caller"
   "(defn unproven-call-of-helper! [row] (db/insert-note! row))
    (defn unproven-call-with-model! [row] (db/insert-any! :model/Note row))
    (defn unproven-held-model! [row] (doseq [m model/models] (t2/insert! m row)))
    (defn unproven-connection! [conn row] (t2/insert! :conn conn :model/Note row))
    (defn unproven-table! [row] (t2/insert! :note row))
    (defn unproven-honeysql! [row] (t2/query {:insert-into :note :values [row]}))
    (defn unproven-honeysql-helper! [row] (t2/query (sql.helpers/insert-into :note [row])))
    (defn unproven-honeysql-model! [] (t2/query {:update [(t2/table-name :model/Note) :n] :set {:a 1}}))
    (defn unproven-write-after! [note]
      (u.rec/with-proven-write [:model/Note] Note [note] nil)
      (t2/update! :model/Note 1 {}))
    (defn unproven-other-model! [memo]
      (u.rec/with-proven-write [:model/Memo] Memo [memo] (db/insert-note! memo)))
    (declare unproven-cycle-b!)
    (defn unproven-cycle-a! [row] (db/insert-note! row) (unproven-cycle-b! row))
    (defn unproven-cycle-b! [row] (unproven-cycle-a! row))
    (defn unproven-recursion! [row] (unproven-recursion! (db/insert-note! row)))
    (defmethod handle :note [_ row] (t2/update! :model/Note 1 row))
    (api.macros/defendpoint :post \"/\" :- :any \"Doc.\" [_route _query body] (db/insert-note! body))
    (comment (db/insert-note! {}))"

   "metabase.app-db.custom-migrations.sample"
   "(defn migrate! [] (t2/insert! :note {}))"})

(defn- problems
  "What the check reports in the `namespace->code`, with file names relative to the directory of the code."
  [namespace->code]
  (mt/with-temp-dir [dir nil]
    (doseq [[ns-name code] namespace->code]
      (spit (io/file dir (str ns-name ".clj")) (str "(ns " ns-name " " requires ")\n" code)))
    (mapv #(str/replace % (str dir "/") "") (proven-writes/problems [(str dir)]))))

(defn- unproven-functions
  "The functions that the check reports in the `namespace->code`, without the row of a top-level form."
  [namespace->code]
  (mapv #(str/replace (re-find #"^\S+" %) #":\d+$" "") (problems namespace->code)))

(deftest unproven-writes-test
  (testing "each unproven write is reported at its highest caller, and none of the proven or excepted ones"
    (is (= ["sample.caller/defendpoint"
            "sample.caller/defmethod"
            "sample.caller/unproven-call-of-helper!"
            "sample.caller/unproven-call-with-model!"
            "sample.caller/unproven-connection!"
            "sample.caller/unproven-cycle-a!"
            "sample.caller/unproven-held-model!"
            "sample.caller/unproven-honeysql!"
            "sample.caller/unproven-honeysql-helper!"
            "sample.caller/unproven-honeysql-model!"
            "sample.caller/unproven-other-model!"
            "sample.caller/unproven-recursion!"
            "sample.caller/unproven-table!"
            "sample.caller/unproven-write-after!"
            "sample.db/unproven-raw!"]
           (unproven-functions (update sample "sample.model" str proven-model)))))
  (testing "with no proven model, nothing is reported"
    (is (= [] (unproven-functions sample)))))

(deftest message-test
  (testing "a message names the function, its file and line, the calls down to the write, and what to do"
    (is (= [(str "sample.caller/create! (sample.caller.clj:11) can write :model/Note without a sealed value:\n"
                 "  sample.caller/create!\n"
                 "  -> sample.db/insert-note!\n"
                 "  -> toucan2.core/insert! (sample.db.clj:10)\n"
                 "Call a write function of the model with a sealed value, or take a sealed value as an argument and write "
                 "inside (u.rec/with-proven-write [:model/Note] <its type> [<the value>] ...).")]
           (problems {"sample.model"  proven-model
                      "sample.db"     "(defn insert-note! [row] (t2/insert! :model/Note row))"
                      "sample.caller" "\n(defn create! [row] (db/insert-note! row))"}))))
  (testing "a write by HoneySQL is named by its keyword"
    (is (=? [#"(?s).*\n  -> :insert-into \(sample\.model\.clj:10\)\n.*"]
            (problems {"sample.model" (str proven-model "(t2/query {:insert-into (t2/table-name :model/Note)})")})))))
