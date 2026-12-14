import { match } from "ts-pattern";
import { t } from "ttag";

import { isDate } from "metabase-lib/v1/types/utils/isa";
import type {
  EventTableSettingKey,
  Field,
  FieldVisibilityType,
  Table,
} from "metabase-types/api";

export const EVENT_TABLE_ENTITY_TYPE = "entity/EventTable";

export const REQUIRED_ROLE_KEYS = [
  "columns.timestamp",
  "columns.person",
] as const satisfies readonly EventTableSettingKey[];

export const OPTIONAL_ROLE_KEYS = [
  "columns.event_name",
  "columns.session",
] as const satisfies readonly EventTableSettingKey[];

/** The keys of the roles the Events tab edits. */
export type EditableRoleKey =
  | (typeof REQUIRED_ROLE_KEYS)[number]
  | (typeof OPTIONAL_ROLE_KEYS)[number];

export function getColumnRoleLabel(key: EditableRoleKey): string {
  return match(key)
    .with("columns.timestamp", () => t`Event time`)
    .with("columns.person", () => t`Person`)
    .with("columns.event_name", () => t`Event name`)
    .with("columns.session", () => t`Session`)
    .exhaustive();
}

export function isEventTable(table: Pick<Table, "entity_type">): boolean {
  return table.entity_type === EVENT_TABLE_ENTITY_TYPE;
}

const EXCLUDED_VISIBILITY_TYPES: ReadonlySet<FieldVisibilityType> = new Set([
  "sensitive",
  "retired",
]);

/**
 * The table's columns that can play the role with this key. Sensitive ("Do not include") and
 * retired columns can't play any role, because queries can't use them.
 */
export function getColumnRoleFields(
  table: Pick<Table, "fields">,
  key: EventTableSettingKey,
): Field[] {
  const fields = (table.fields ?? []).filter(
    (field) =>
      field.parent_id == null &&
      !EXCLUDED_VISIBILITY_TYPES.has(field.visibility_type),
  );
  return key === "columns.timestamp" ? fields.filter(isDate) : fields;
}

/**
 * The name of the column a user set for the role with this key, or `null`
 * when none is set or the column can't play the role, for example because it
 * was dropped.
 */
export function getColumnRoleValue(
  table: Pick<Table, "fields" | "event_settings">,
  key: EventTableSettingKey,
): string | null {
  const columnName = table.event_settings?.[key];
  const fits =
    columnName != null &&
    getColumnRoleFields(table, key).some((field) => field.name === columnName);
  return fits ? columnName : null;
}

/**
 * Whether product analysis can use the table: it's an event table, and a
 * column is set for every required role. When the table has its fields, each
 * column must also still be in the table and fit its role. Without them, as in
 * `GET /api/table`, only the column names in its settings are checked.
 */
export function isEventTableSetUp(
  table: Pick<Table, "entity_type" | "fields" | "event_settings">,
): boolean {
  const hasColumn = (key: EventTableSettingKey) =>
    table.fields === undefined
      ? table.event_settings?.[key] != null
      : getColumnRoleValue(table, key) != null;
  return isEventTable(table) && REQUIRED_ROLE_KEYS.every(hasColumn);
}
