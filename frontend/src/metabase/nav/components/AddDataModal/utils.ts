import type { Database } from "metabase-types/api";

export type AddDataTab = "db" | "csv" | "gsheets";

export function getCanUploadToDatabase(
  databases: Database[] | undefined,
): boolean {
  return databases?.some((database) => database.can_upload) ?? false;
}
