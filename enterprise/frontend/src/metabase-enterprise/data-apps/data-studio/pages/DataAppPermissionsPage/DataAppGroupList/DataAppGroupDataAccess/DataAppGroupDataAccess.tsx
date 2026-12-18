import { msgid, ngettext, t } from "ttag";

import { Box } from "metabase/ui";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";
import { useGetDataAppGroupPermissionWarningsQuery } from "metabase-enterprise/api";
import type { DataApp, DataAppGroup } from "metabase-types/api";

type DataAppGroupDataAccessProps = {
  app: DataApp;
  group: DataAppGroup;
};

export function DataAppGroupDataAccess({
  app,
  group,
}: DataAppGroupDataAccessProps) {
  const { data: warnings } = useGetDataAppGroupPermissionWarningsQuery(
    app.slug,
  );

  if (warnings == null) {
    return EMPTY_CELL_PLACEHOLDER;
  }

  const warning = warnings.find(({ group_id }) => group_id === group.id);
  if (warning == null) {
    return t`All tables`;
  }

  const tableCount = warning.missing_tables.length;
  const actionCount = warning.missing_actions.length;
  return (
    <Box c="feedback-negative">
      {tableCount > 0 && (
        <Box>
          {ngettext(
            msgid`Missing ${tableCount} table`,
            `Missing ${tableCount} tables`,
            tableCount,
          )}
        </Box>
      )}
      {actionCount > 0 && (
        <Box>
          {ngettext(
            msgid`Missing ${actionCount} action`,
            `Missing ${actionCount} actions`,
            actionCount,
          )}
        </Box>
      )}
    </Box>
  );
}
