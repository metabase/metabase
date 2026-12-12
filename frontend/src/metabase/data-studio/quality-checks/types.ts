import type { Table, UserInfo } from "metabase-types/api";

import type {
  QUALITY_CHECK_RESULTS,
  QUALITY_CHECK_SCHEDULES,
  QUALITY_CHECK_STATUSES,
  QUALITY_CHECK_TYPES,
} from "./constants";

export type QualityCheckId = number;

export type QualityCheckType = (typeof QUALITY_CHECK_TYPES)[number];

export type QualityCheckResult = (typeof QUALITY_CHECK_RESULTS)[number];

/** The result of the last run, or `never_run` for a check without runs. */
export type QualityCheckStatus = (typeof QUALITY_CHECK_STATUSES)[number];

export type QualityCheckSchedule = (typeof QUALITY_CHECK_SCHEDULES)[number];

export type QualityCheckTable = Pick<
  Table,
  "id" | "db_id" | "schema" | "display_name"
> & {
  database_name: string;
};

export type QualityCheckOwner = Pick<UserInfo, "id" | "common_name" | "email">;

export type QualityCheckRun = {
  result: QualityCheckResult;
  started_at: string;
  message: string | null;
};

export type QualityCheck = {
  id: QualityCheckId;
  name: string;
  description: string | null;
  type: QualityCheckType;
  table: QualityCheckTable;
  schedule: QualityCheckSchedule;
  owner: QualityCheckOwner | null;
  /** Newest first. Empty for a check that has never run. */
  runs: QualityCheckRun[];
};

export type CreateQualityCheckRequest = Pick<
  QualityCheck,
  "name" | "description" | "type" | "table" | "schedule" | "owner"
>;

export type UpdateQualityCheckRequest = Partial<
  Pick<QualityCheck, "schedule" | "description">
>;

export type QualityCheckFilters = {
  statuses: QualityCheckStatus[];
  types: QualityCheckType[];
};
