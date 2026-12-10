(ns metabase.sync.api.metadata-sync
  "`/api/warehouse/metadata/*` endpoints, which an app calls to copy the warehouse metadata of a Database from one
  Metabase, the sender, to another, the receiver. No Metabase calls another: the app carries each request and answer.

  - On the sender: `POST /metadata/changes` answers a request with the next part of what differs.
  - On the receiver: `POST /metadata/request` builds the next request, and `POST /metadata/apply` applies an answer.

  The app repeats `request`, `changes` and `apply` while the result of `apply` has `more`. The docstring of `apply`
  says when the app stops with an error, and what it does after a lost response.

  The routes read and write the metadata of the default remote sync worktree, as sync does."
  (:require
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.sync.metadata-sync.login :as login]
   [metabase.sync.metadata-sync.receive :as receive]
   [metabase.sync.metadata-sync.send :as send]
   [metabase.sync.metadata-sync.wire :as wire]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(api.macros/defendpoint :post "/metadata/changes" :- ::wire/response
  "What differs between the warehouse metadata of the Database named `database`, with the engine `engine`, and the
  receiver's blocks in `known`, in a format version that `format_versions` names. A request with no `known` gets
  everything, over several answers. An answer holds the database values when they differ, and one kind of entry, up to a
  soft limit: the tables (each Table with its Fields) while a tables block differs, else the links (FK targets) while a
  links block differs, else the stats (row counts and field values). Each batch names the key ranges it describes in
  full (`covers`), and each entry has a `hash`. `more` says whether to ask again. Every answer names the `database` and
  `engine` of its request, and repeats its `receiver_database_id` and `receiver_instance_id`. Needs a superuser.

  Errors, each with an `error-code` in the body, so that a caller can tell them from a 404 of a Metabase without this
  endpoint:

  - 400 `metadata-sync-format-version-not-read`: `format_versions` does not name the version this Metabase writes, as
    the `[1]` of a receiver of version 1 does not.
  - 404 `metadata-sync-database-not-found`: no Database has exactly this name and engine. Stub Databases, the audit
    Database and the destination Databases of database routing are left out.
  - 409 `metadata-sync-database-ambiguous`: several Databases have this name and engine.
  - 422 `metadata-sync-database-not-ready`: the Database's first sync is not complete.

  A request that names the version this Metabase writes and has no `receiver_database_id` or no `receiver_instance_id`
  gets a 400 with no error code."
  [_route-params
   _query-params
   body :- ::wire/request]
  (api/check-superuser)
  (mdb/with-default-worktree-scope
    (send/changes-response! body)))

(api.macros/defendpoint :post "/metadata/request" :- ::wire/request
  "The request to send to the other Metabase's `POST /api/warehouse/metadata/changes` for the metadata of the Database
  with `database_id`, with what this Metabase has of it, as blocks of hashes. `receiver_instance_id` names this
  Metabase, so that it can refuse an answer to the request of another one. Needs a superuser. No sync of the
  Database may run until the copy ends: the caller sees to that, for example with `disable-auto-sync` on.

  Errors, each with an `error-code` in the body:

  - 404 `metadata-sync-no-database`: there is no Database with this id.
  - 400 `metadata-sync-database-not-loadable`: a stub Database, the audit Database, or a destination Database of
    database routing."
  [_route-params
   _query-params
   {database-id :database_id} :- [:map {:closed true}
                                  [:database_id ::lib.schema.id/database]]]
  (api/check-superuser)
  (mdb/with-default-worktree-scope
    (receive/request! database-id)))

(mr/def ::answer
  "The other Metabase's answer, open so that the receiver sees every key it has: an answer of another version is then
  refused with an error code of its own, not stripped."
  [:map {:closed false, :description "the other Metabase's answer, which the receiver checks"}])

(api.macros/defendpoint :post "/metadata/apply" :- ::receive/result
  "Apply `response`, the other Metabase's answer to a request from `POST /api/warehouse/metadata/request`, to the
  Database with `database_id`. It makes the Tables and Fields in the ranges the answer covers equal to the sender's:
  it inserts the Tables it does not have, updates the ones it has in place, retires each Table in a covered range
  that the answer does not hold, and replaces FK targets, row counts and the field values the sender sends. A copy
  owns every Table of this Database, so a Table that no sender ever had is retired too. On a Table that is published
  here, the columns a user can set follow this Metabase's settings, not the sender's. Returns `more`, whether to ask
  again, `progress`, whether the answer changed what the next request is built from, and counts of what it did. Each
  inserted Table counts as synced at once, and after the last answer the Database does too. After the last answer,
  this Metabase also reads the values that depend on its own warehouse login, which no answer holds: the Database's
  default schema, and whether each Table is writable, with one query for each of the two values, not one per Table.
  Needs a superuser.

  An answer is applied in one transaction, so a refused answer writes nothing and can be sent again. After a lost
  response, send a new request, not the same answer. Never apply an answer after a later one, which would undo what the
  later one did.

  `more` with no `progress` means that the answer had nothing new for the Database. Stop with an error then, except in
  two cases: after a lost response of an earlier `apply`, which can still be running, and while another copy into this
  Database runs. Until that `apply` or that copy ends, an answer can have no `progress`, or fail with
  `metadata-sync-apply-failed`, although the copy can go on: send a new request.
  No answer says when that `apply` or that copy ends, and a write can fail with the same error each time, so set a
  limit, such as a number of rounds or a time, and stop with an error when it is reached.

  What only a newer sender sends is left out: a key, a batch type or a link kind that this version does not know, a
  value it does not take, such as a type that only a newer Metabase knows or a name longer than its column, and an
  entry it cannot read. A null is a key left out. The counts say how many it left out:

  - `values_dropped`: values.
  - `tables_skipped`: Tables, with their Fields, that it takes no row for or cannot read.
  - `left_out`: Fields that it takes no row for, with their nested Fields, and batches, links and stats entries.

  Errors: the ones of `POST /api/warehouse/metadata/request`, and 422 for an answer it does not apply. Before any
  write:

  - `metadata-sync-format-version-differs`: the answer has a format version that this version does not read.
  - `metadata-sync-malformed-response`: the answer has no format version, Database, engine, `receiver_database_id`,
    `receiver_instance_id`, `more`, or list of batches with a type each.
  - `metadata-sync-answer-of-another-database`: the answer names another Database or engine than this one, or is the
    answer to a request for another Database of this Metabase or to a request of another Metabase.

  And `metadata-sync-apply-failed` for a write that failed. No 422 message holds a value of the answer other than its
  format version."
  [_route-params
   _query-params
   {database-id :database_id :keys [response]} :- [:map {:closed true}
                                                   [:database_id ::lib.schema.id/database]
                                                   [:response    ::answer]]]
  (api/check-superuser)
  (mdb/with-default-worktree-scope
    (u/prog1 (receive/apply-response! database-id response)
      (when-not (:more <>)
        (login/read-values! database-id)))))
