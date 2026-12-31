# Allow disabling scheduled metadata sync per database

Fixes https://github.com/metabase/metabase/issues/10398

Adds a `database-enable-scheduled-sync` boolean setting (default `true`) in `metabase_database.settings` so scheduled metadata syncing can be disabled per database without a schema migration.

- **Scheduling**: When set to `false`, the Quartz `SyncAndAnalyzeDatabase` trigger is removed while preserving `metadata_sync_schedule` so re-enabling restores the previous schedule. `sync-and-analyze-database*!` also checks the setting as a backstop and unschedules any stale trigger.
- **Unchanged sync paths**: Initial sync on DB creation, manual sync (`POST /api/database/:id/sync_schema`), `/api/notify/db/:id`, and `UpdateFieldValues` scans keep working.
- **API & validation**: `POST /api/database` accepts optional `:settings` (sharing validation/merge with `PUT /api/database/:id`), boolean DB-local settings now reject non-boolean values with HTTP 400, toggling the setting doesn't tear down JDBC pools (broader cleanup tracked in [QUE-1501](https://linear.app/metabase/issue/QUE-1501/stop-reconstituting-driver-connection-pools-on-databasesettings)), and turning off custom scheduling or stubbing a DB clears the override.
- **UI**: Adds a **Database syncing** switch under **Choose when syncs and scans happen**, leaving the schedule controls visible and disabled when off, and only submits `settings["database-enable-scheduled-sync"]`.
- **Doctor**: `database_status` and `database_overview` report when scheduled sync and analyze is disabled.

### Reviewer roadmap (why 31 files)

The core behavior lives in **8 files**; **9 files** (~60% of the diff) are tests, and **14 files** are small plumbing/supporting changes you can skim.

- **Core backend (5 files — start here)**
  - `src/metabase/sync/settings.clj` — defines `database-enable-scheduled-sync`
  - `src/metabase/sync/task/sync_databases_trigger.clj` — deletes/recreates the Quartz trigger
  - `src/metabase/sync/task/sync_databases.clj` — runtime guard + stale-trigger cleanup in `sync-and-analyze-database*!`
  - `src/metabase/warehouses/models/database.clj` — adds `:settings` to `trigger-columns`; clears override when custom scheduling is turned off or DB is stubbed
  - `src/metabase/warehouses_rest/api.clj` — shares settings merge/validation between `PUT` and `POST /api/database`
- **Core frontend (3 files — start here for FE)**
  - `frontend/src/metabase/databases/components/DatabaseSyncScheduleField/DatabaseSyncScheduleField.tsx` — adds the **Database syncing** toggle switch
  - `frontend/src/metabase/databases/utils/schema.ts` — submits only `settings["database-enable-scheduled-sync"]` (gated on `let-user-control-scheduling`)
  - `frontend/src/metabase/databases/components/DatabaseForm/context/utils.ts` — dirty-state normalization
- **Small supporting changes (14 files — safe to skim)**
  - *Backend guards, validation, & Doctor (5 files)*: `driver_notifications.clj` (1-line pool-teardown exclusion), `setting.clj` (boolean type validation), `actions/settings.clj` (nil `:id` guard on DB create), `warehouses/db.clj` + `doctor/tools/warehouse.clj` (Doctor reporting)
  - *Frontend `disabled` plumbing & styling (9 files)*: threading `disabled` through `Schedule/{Schedule,components,GroupControlsTogether,CronExpressionInput,Schedule.module.css}`, extracting `getSharedSwitchProps` in `databases/components/{styles,DatabaseDetailField,DatabaseScheduleToggleField}`, and 2 lines in `metabase-types/api/database.ts`
- **Tests (9 files)**
  - Backend: `sync_databases_test.clj`, `warehouses_rest/api_test.clj`, `setting_test.clj`, `driver_notifications_test.clj`, `doctor/tools/warehouse_test.clj`
  - Frontend: `Schedule.unit.spec.tsx`, `DatabaseForm/tests/{schedule.unit.spec.tsx,setup.tsx}`, `DatabaseForm/context/utils.unit.spec.ts`

Docs: `docs/databases/sync-scan.md` ("Database syncing" under "Choose when syncs and scans happen") only documents hourly/daily schedule options and needs a separate docs change to cover disabling scheduled sync.

| Before | After (enabled) | After (disabled) |
| --- | --- | --- |
| <img width="1564" height="472" alt="before-sync-schedule" src="https://github.com/user-attachments/assets/6f5caedb-f55e-4408-b2b5-8a6d57d37a0d" />|<img width="1564" height="472" alt="after-sync-enabled" src="https://github.com/user-attachments/assets/69bc9fe6-efb7-4812-8445-5be1ab2baa30" />| <img width="1564" height="472" alt="after-sync-disabled" src="https://github.com/user-attachments/assets/06899e4e-4802-4d4f-b71d-f98d75db3836" />|



Code review: https://shares.metabase.fyi/review-disable-db-sync-72a5ca/

