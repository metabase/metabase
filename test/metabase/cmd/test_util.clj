(ns metabase.cmd.test-util
  (:require
   [metabase.cmd.copy.h2 :as copy.h2]
   [metabase.test.initialize.db :as initialize.db]
   [metabase.util.files :as u.files]))

(set! *warn-on-reflection* true)

(def fixture-db-file-path
  (delay
    (let [original-file "frontend/test/__runner__/test_db_fixture.db.mv.db"]
      (u.files/copy-file! (u.files/get-path original-file) (u.files/get-path (System/getProperty "java.io.tmpdir") "test_db_fixture.db.mv.db"))
      (str (u.files/get-path (System/getProperty "java.io.tmpdir") "test_db_fixture.db")))))

(defn seed-h2-dump-file!
  "Pre-seed an H2 dump file from the pinned H2 snapshot so `dump-to-h2!` with `:keep-existing? true` skips replaying
  the full Liquibase changelog on the empty target."
  [h2-filename]
  (copy.h2/delete-existing-h2-database-files! h2-filename)
  (initialize.db/load-snapshot-if-empty! :h2 (copy.h2/h2-data-source h2-filename)))
