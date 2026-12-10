import type { Field, Table, TableId } from "metabase-types/api";

import { getColumnRoleFields, getColumnRoleValue } from "./event-tables";

/** The field of the event table's person column, or undefined while none is set. */
export function getPersonField(
  table: Pick<Table, "fields" | "event_settings">,
): Field | undefined {
  const columnName = getColumnRoleValue(table, "columns.person");
  return getColumnRoleFields(table, "columns.person").find(
    (field) => field.name === columnName,
  );
}

/**
 * The people table: the table the person column's foreign key points to, or
 * undefined when it points nowhere or back at the event table.
 */
export function getPeopleTableId(
  table: Pick<Table, "id" | "fields" | "event_settings">,
): TableId | undefined {
  const target = getPersonField(table)?.target;
  return target != null && target.table_id !== table.id
    ? target.table_id
    : undefined;
}
