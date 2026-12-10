(ns metabase.sync.api.metadata-sync
  "`/api/warehouse/metadata/*` endpoints, which an app calls to copy the warehouse metadata of a Database from one
  Metabase, the sender, to another, the receiver. No Metabase calls another: the app carries each request and answer.

  - On the sender: `POST /metadata/changes` answers a request with the next page of the metadata.
  - On the receiver: `POST /metadata/request` builds the next request, and `POST /metadata/apply` applies an answer.

  The app repeats `request`, `changes` and `apply` while the result of `apply` has a `next` cursor.

  Each of the three answers 400 in a remote sync worktree other than the default one, which can read columns of its own
  copies of tables in place of those of the warehouse."
  (:require
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.sync.core :as sync]
   [metabase.sync.metadata-sync.receive :as receive]
   [metabase.sync.metadata-sync.send :as send]
   [metabase.sync.metadata-sync.wire :as wire]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(api.macros/defendpoint :post "/metadata/changes" :- ::wire/response
  "The next page of the warehouse metadata of the Database named `database`, with the engine `engine`, from the
  cursor `after`, or from the start without one, in a format version that `format_versions` names (version 1 when it
  names none). The first answer holds the database values, then the tables (each
  Table with its Fields), the links (FK targets) and the stats (row counts and field values) follow, in that order, a
  page at a time. Every answer names the `database` and `engine` of its request. Ask again with the answer's `next`
  while it has one. Needs a superuser.

  Errors, each with an `error-code` in the body, so that a caller can tell them from a 404 of a Metabase without this
  endpoint:

  - 400 `metadata-sync-format-version-not-read`: `format_versions` does not name the version this Metabase writes.
  - 400 `metadata-sync-bad-cursor`: `after` is not a cursor this Metabase writes, such as one of another version.
  - 404 `metadata-sync-database-not-found`: no Database has exactly this name and engine. Stub Databases, the audit
    Database and the destination Databases of database routing are left out.
  - 409 `metadata-sync-database-ambiguous`: several Databases have this name and engine.
  - 422 `metadata-sync-database-not-ready`: the Database's first sync is not complete."
  [_route-params
   _query-params
   body :- ::wire/request]
  (api/check-superuser)
  (sync/check-default-worktree)
  (send/changes-response body))

(api.macros/defendpoint :post "/metadata/request" :- ::wire/request
  "The request to send to the other Metabase's `POST /api/warehouse/metadata/changes` for the metadata of the Database
  with `database_id`, from the cursor `after`. Needs a superuser. No sync of the Database may run until the seed
  ends: the caller sees to that, for example with `disable-auto-sync` on.

  Errors, each with an `error-code` in the body:

  - 404 `metadata-sync-no-database`: there is no Database with this id.
  - 400 `metadata-sync-database-not-loadable`: a stub Database, the audit Database, or a destination Database of
    database routing."
  [_route-params
   _query-params
   {:keys [database_id after]} :- [:map {:closed true}
                                   [:database_id ::lib.schema.id/database]
                                   [:after       {:optional true} [:maybe ::wire/cursor]]]]
  (api/check-superuser)
  (sync/check-default-worktree)
  (receive/request database_id after))

(mr/def ::answer
  "The other Metabase's answer, open so that the receiver sees every key it has: an answer of another version is then
  refused with an error code of its own, not stripped."
  [:map {:closed false, :description "the other Metabase's answer, which the receiver checks"}])

(api.macros/defendpoint :post "/metadata/apply" :- ::receive/result
  "Apply `response`, the other Metabase's answer to a request from `POST /api/warehouse/metadata/request`, to the
  Database with `database_id`, which has no Tables before the seed. It inserts the Tables the Database has no row
  for, with their Fields, and fills FK targets, row counts and field values that are empty. Returns the cursor of the
  next request, `next`, when there is one, and counts of what it did. Each inserted Table counts as synced at once,
  and after the last answer the Database does too, also when that answer has no batches. Needs a superuser.

  An answer is applied in one transaction, so a refused answer writes nothing and can be sent again. An answer
  applied again writes nothing.

  What only a newer sender sends is left out: a key, a batch type or a link kind that this version does not know, a
  value it does not take, such as a type that only a newer Metabase knows or a name longer than its column, and an
  entry it cannot read. A null is a key left out. The counts say how many values (`values_dropped`), Tables
  (`tables_skipped`), and batches, links and stats entries (`left_out`) it left out.

  Errors: the ones of `POST /api/warehouse/metadata/request`, and 422 for an answer it does not apply. Before any
  write:

  - `metadata-sync-format-version-differs`: the answer has a format version that this version does not read.
  - `metadata-sync-malformed-response`: the answer has no format version, Database, engine, or list of batches with
    a type each.
  - `metadata-sync-answer-of-another-database`: the answer names another Database or engine than this one.

  And `metadata-sync-apply-failed` for a write that failed. No message holds a value of the answer."
  [_route-params
   _query-params
   {:keys [database_id response]} :- [:map {:closed true}
                                      [:database_id ::lib.schema.id/database]
                                      [:response    ::answer]]]
  (api/check-superuser)
  (sync/check-default-worktree)
  (receive/apply-response! database_id response))
