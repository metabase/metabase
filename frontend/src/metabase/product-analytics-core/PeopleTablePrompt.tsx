import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { canAccessDataStudio } from "metabase/common/data-studio/selectors";
import { useSelector } from "metabase/redux";
import { Text, type TextProps } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Table } from "metabase-types/api";

import { isEventTable } from "./event-tables";
import { getPeopleTableId, getPersonField } from "./people-table";

type PeopleTablePromptProps = Pick<TextProps, "size" | "className"> & {
  table: Table;
  setUpMessage: string;
  askAdminMessage: string;
};

/**
 * Asks for a people table while the event table's person column has no
 * foreign key to one. Someone who can edit the table in Data Studio gets a link
 * to the person column's field there. Renders nothing on a table that isn't
 * an event table, before a person column is set, or once a people table is
 * linked.
 */
export function PeopleTablePrompt({
  table,
  setUpMessage,
  askAdminMessage,
  ...textProps
}: PeopleTablePromptProps) {
  const hasDataStudioAccess = useSelector(canAccessDataStudio);
  const personField = getPersonField(table);

  if (
    !isEventTable(table) ||
    personField === undefined ||
    getPeopleTableId(table) !== undefined
  ) {
    return null;
  }

  if (!table.can_write || !hasDataStudioAccess) {
    return (
      <Text c="text-secondary" {...textProps}>
        {askAdminMessage}
      </Text>
    );
  }

  const fieldUrl = Urls.dataStudioData({
    databaseId: table.db_id,
    schemaName: table.schema,
    tableId: table.id,
    tab: "field",
    fieldId: personField.id,
  });
  return (
    <Text c="text-secondary" {...textProps}>
      {setUpMessage}{" "}
      <Link variant="brand" to={fieldUrl}>
        {t`Set up a foreign key`}
      </Link>
    </Text>
  );
}
