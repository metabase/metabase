import * as Lib from "metabase-lib";

/** Whether the current user can see and edit `query` as a native query. */
export const canWriteNativeQuery = (query: Lib.Query): boolean =>
  Lib.databaseDisplayInfo(query)?.nativePermissions === "write";
