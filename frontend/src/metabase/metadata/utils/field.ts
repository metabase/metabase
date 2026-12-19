/* eslint-disable @typescript-eslint/no-unsafe-call, @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import { is_coerceable } from "cljs/metabase.types.core";
import { getNullDisplayValue } from "metabase/utils/constants";
import { getGlobalSettingsForColumn } from "metabase/viz-core";
import { TYPE } from "metabase-lib/v1/types/constants";
import { isTypeFK, isTypePK, isa } from "metabase-lib/v1/types/utils/isa";
import type {
  Database,
  Field,
  FieldFormattingSettings,
  SchemaName,
  Table,
} from "metabase-types/api";

import { hasDatabaseFeature } from "./database";
import { getSchemaDisplayName } from "./schema";

/**
 * Predicate to decide whether `field1` is comparable with `field2`.
 *
 * Currently only the MongoBSONID erroneous case is ruled out to fix the issue #49149. To the best of my knowledge
 * there's no logic on FE to reliably decide whether two columns are comparable. Trying to come up with that in ad-hoc
 * manner could disable some cases that users may depend on.
 */
export function areFieldsComparable(
  field1: Pick<Field, "effective_type">,
  field2: Pick<Field, "effective_type">,
): boolean {
  return field1.effective_type === "type/MongoBSONID" ||
    field2.effective_type === "type/MongoBSONID"
    ? field1.effective_type === field2.effective_type
    : true;
}

export function canCoerceFieldType(field: Field): boolean {
  // GHY-3388: also surface the cast UI when the field is in a state the user
  // needs to fix from the UI — either coercion_strategy is already set (so they
  // can clear or change it) or effective_type has drifted away from base_type
  // (so they can repair via toggle on/off, which clears the coercion and resets
  // effective_type=base_type via PUT /api/field/:id).
  return (
    field.coercion_strategy != null ||
    (field.effective_type != null &&
      field.effective_type !== field.base_type) ||
    (!isTypeFK(field.semantic_type) && is_coerceable(field.base_type))
  );
}

export function getFieldCurrency(
  fieldSettings?: FieldFormattingSettings,
): string {
  if (fieldSettings?.currency) {
    return fieldSettings.currency;
  }

  const globalSettings: FieldFormattingSettings = getGlobalSettingsForColumn();
  if (globalSettings.currency) {
    return globalSettings.currency;
  }

  return "USD";
}

export const getFieldRawName = (field: Field) => {
  return field.nfc_path ? field.nfc_path.join(".") : field.name;
};

export function getFieldDisplayName(
  field: Field,
  table?: Table | undefined,
  schema?: SchemaName | undefined,
): string {
  const fieldDisplayName =
    field.dimensions?.[0]?.name ||
    field.display_name ||
    getFieldRawName(field) ||
    getNullDisplayValue();

  if (table) {
    if (schema) {
      return `${getSchemaDisplayName(schema)}.${table.display_name} → ${fieldDisplayName}`;
    }

    return `${table.display_name} → ${fieldDisplayName}`;
  }

  return fieldDisplayName;
}

export function canFieldUnfoldJson(field: Field, database: Database): boolean {
  return (
    isa(field.base_type, TYPE.JSON) &&
    database != null &&
    hasDatabaseFeature(database, "nested-field-columns")
  );
}

export function isFieldJsonUnfolded(field: Field, database: Database): boolean {
  const databaseJsonUnfolding = database.details?.["json-unfolding"];

  return (
    field.json_unfolding ??
    (typeof databaseJsonUnfolding === "boolean" ? databaseJsonUnfolding : true)
  );
}

function getFieldType(field: Field): string {
  return field.effective_type ?? field.base_type;
}

function isNestedField(field: Field): boolean {
  return field.nfc_path != null || field.parent_id != null;
}

function isSearchIndexablePk(field: Field): boolean {
  return isa(getFieldType(field), TYPE.Integer);
}

export function canFieldBeSearchIndexed(
  field: Field,
  tableFields: Field[],
): boolean {
  const pkFields = tableFields.filter((tableField) =>
    isTypePK(tableField.semantic_type),
  );

  return (
    isa(getFieldType(field), TYPE.Text) &&
    !isNestedField(field) &&
    pkFields.length === 1 &&
    isSearchIndexablePk(pkFields[0])
  );
}
