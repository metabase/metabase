import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { Text, type TextProps } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Table } from "metabase-types/api";

import { isEventTable } from "./event-tables";
import { getPeopleTableId, getPersonField } from "./people-table";
import { useCanEditTableInDataStudio } from "./use-can-edit-table-in-data-studio";

type PeopleTablePromptProps = Pick<TextProps, "size" | "className"> & {
  table: Table;
  /**
   * The person column's name, which can differ from the table's own when an
   * analysis keeps the column it was saved with. `null` when there's none.
   */
  personColumnName: string | null;
  setUpMessage: string;
  askAdminMessage: string;
};

/**
 * Asks for a people table while the person column has no foreign key to one.
 * Someone who can edit the table in Data Studio gets a link to the person
 * column's field there. Renders nothing on a table that isn't an event table,
 * without a person column in the table, or once a people table is linked.
 */
export function PeopleTablePrompt({
  table,
  personColumnName,
  setUpMessage,
  askAdminMessage,
  ...textProps
}: PeopleTablePromptProps) {
  const canEditTable = useCanEditTableInDataStudio(table);
  const personField =
    personColumnName !== null
      ? getPersonField(table, personColumnName)
      : undefined;

  if (
    !isEventTable(table) ||
    personField === undefined ||
    getPeopleTableId(table, personField) !== undefined
  ) {
    return null;
  }

  if (!canEditTable) {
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
