import { canAccessDataStudio } from "metabase/common/data-studio/selectors";
import { useSelector } from "metabase/redux";
import type { Table } from "metabase-types/api";

/** Whether the current user can open the table in Data Studio and edit it. */
export const useCanEditTableInDataStudio = (table: Table) => {
  const hasDataStudioAccess = useSelector(canAccessDataStudio);
  return table.can_write === true && hasDataStudioAccess;
};
