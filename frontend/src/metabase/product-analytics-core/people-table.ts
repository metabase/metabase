import type { Field, Table, TableId } from "metabase-types/api";

import { getColumnRoleFields } from "./event-tables";

/**
 * The field of the event table's column with this name, if it can be a
 * person column.
 */
export function getPersonField(
  table: Pick<Table, "fields">,
  personColumnName: string,
): Field | undefined {
  return getColumnRoleFields(table, "columns.person").find(
    (field) => field.name === personColumnName,
  );
}

/**
 * The people table: the table the person field's foreign key points to, or
 * undefined when it points nowhere or back at the event table.
 */
export function getPeopleTableId(
  table: Pick<Table, "id">,
  personField: Pick<Field, "target">,
): TableId | undefined {
  const { target } = personField;
  return target != null && target.table_id !== table.id
    ? target.table_id
    : undefined;
}
