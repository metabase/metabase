import { useMemo } from "react";
import { t } from "ttag";

import {
  areFieldsComparable,
  getFieldDisplayName,
} from "metabase/metadata/utils/field";
import {
  Group,
  Icon,
  Select,
  SelectItemWithDescription,
  type SelectProps,
  Tooltip,
  rem,
} from "metabase/ui";
import { isFK } from "metabase-lib/v1/types/utils/isa";
import type { Field, FieldId } from "metabase-types/api";

// Only the type-classification + FK target fields are read on the input
// `field`; the rich `Field.table` shape is only needed on the candidate
// `idFields`. Widening to this minimal shape lets callers pass
// normalized/stub shapes without casting.
export type FkTargetPickerField = {
  effective_type?: Field["effective_type"];
  semantic_type?: Field["semantic_type"];
  fk_target_field_id?: Field["fk_target_field_id"];
};

interface Props extends Omit<SelectProps, "data" | "value" | "onChange"> {
  field: FkTargetPickerField;
  idFields: Field[];
  value: FieldId | null;
  isLoading?: boolean;
  withModelLabel?: boolean;
  onChange: (value: FieldId | null) => void;
}

export const FkTargetPicker = ({
  field,
  idFields,
  value,
  comboboxProps,
  disabled,
  isLoading,
  withModelLabel,
  onChange,
  ...props
}: Props) => {
  const { comparableIdFields, hasIdFields, data, optionsByFieldId } =
    useMemo(() => {
      const comparableIdFields = idFields.filter((idField) => {
        return areFieldsComparable(idField, field);
      });
      const hasIdFields = comparableIdFields.length > 0;
      const includeSchema = hasMultipleSchemas(comparableIdFields);
      const data = getData(comparableIdFields, includeSchema);
      const optionsByFieldId = Object.fromEntries(
        data.map((option) => [option.value, option]),
      );

      return { comparableIdFields, data, hasIdFields, optionsByFieldId };
    }, [field, idFields]);

  const getFieldFromValue = (fieldId: string | null) => {
    if (fieldId == null) {
      return null;
    }

    const option = optionsByFieldId[fieldId];
    return option?.field;
  };

  const getFieldIdFromValue = (fieldId: string | null): FieldId => {
    const field = getFieldFromValue(fieldId);

    if (!field) {
      throw new Error("unreachable");
    }

    return field.id;
  };

  const handleChange = (value: string | null) => {
    if (value != null) {
      const fieldId = getFieldIdFromValue(value);
      onChange(fieldId);
    }
  };

  return (
    <Select
      aria-label={t`Foreign key target`}
      comboboxProps={{
        keepMounted: false,
        middlewares: {
          flip: true,
          size: {
            padding: 6,
          },
        },
        position: "bottom-start",
        ...comboboxProps,
      }}
      data={data}
      disabled={disabled || isLoading || !hasIdFields}
      label={withModelLabel ? <ModelLabel /> : undefined}
      filter={({ options, search }) => {
        const query = search.toLowerCase().trim();

        return options.filter((option) => {
          if ("group" in option) {
            return false;
          }

          const field = getFieldFromValue(option.value);

          if (!field) {
            return false;
          }

          return (
            option.label.toLowerCase().includes(query) ||
            field.description?.toLowerCase().includes(query)
          );
        });
      }}
      nothingFoundMessage={t`Didn't find any results`}
      placeholder={
        isLoading
          ? t`Loading…`
          : getFkFieldPlaceholder(field, comparableIdFields)
      }
      renderOption={(item) => {
        const field = getFieldFromValue(item.option.value);
        const selected = getFieldIdFromValue(item.option.value) === value;

        return (
          <SelectItemWithDescription
            selected={selected}
            label={item.option.label}
            description={field?.description}
          />
        );
      }}
      searchable
      value={stringifyValue(value)}
      onChange={handleChange}
      {...props}
    />
  );
};

function ModelLabel() {
  return (
    <Group component="span" gap="xs" wrap="nowrap">
      {t`Foreign key target`}
      <Tooltip
        label={t`Clicking a value of this column opens the matching record in the target table, and joins to that table suggest this column as the join key. Columns of related tables offered without a join follow the foreign key of the database column this column maps to, not this setting.`}
        maw={rem(300)}
      >
        <Icon name="info" />
      </Tooltip>
    </Group>
  );
}

function getData(comparableIdFields: Field[], includeSchema: boolean) {
  return comparableIdFields
    .map((field) => {
      return {
        field,
        label: getFieldDisplayName(
          field,
          field.table,
          includeSchema && field.table ? field.table.schema : undefined,
        ),
        value: stringifyValue(field.id) ?? "",
      };
    })
    .sort((a, b) => a.label.localeCompare(b.label));
}

function stringifyValue(value: FieldId | null): string | null {
  return value === null ? null : JSON.stringify(value);
}

function getFkFieldPlaceholder(field: FkTargetPickerField, idFields: Field[]) {
  const hasIdFields = idFields?.length > 0;
  const isRestrictedFKTargetSelected =
    isFK(field) &&
    field.fk_target_field_id != null &&
    !idFields?.some((idField) => idField.id === field.fk_target_field_id);

  if (isRestrictedFKTargetSelected) {
    return t`Field access denied`;
  }

  return hasIdFields ? t`Select a target` : t`No key available`;
}

function hasMultipleSchemas(fields: Field[]) {
  const schemas = new Set(fields.map((field) => field.table?.schema));
  return schemas.size > 1;
}
