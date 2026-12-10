import { useMemo } from "react";
import { t } from "ttag";

import { getColumnIcon } from "metabase/common/utils/columns";
import {
  getColumnRoleFields,
  getColumnRoleValue,
} from "metabase/product-analytics-core";
import { Group, Icon, Select, SelectItem } from "metabase/ui";
import * as Lib from "metabase-lib";
import type { EventTableSettingKey, Field, Table } from "metabase-types/api";

import S from "../TableAttributes.module.css";

type ColumnRoleInputProps = {
  table: Table;
  roleKey: EventTableSettingKey;
  label: string;
  isRequired: boolean;
  disabled: boolean;
  onChange: (roleKey: EventTableSettingKey, columnName: string | null) => void;
};

export function ColumnRoleInput({
  table,
  roleKey,
  label,
  isRequired,
  disabled,
  onChange,
}: ColumnRoleInputProps) {
  const fieldsByName = useMemo(
    () =>
      new Map(
        getColumnRoleFields(table, roleKey).map((field) => [field.name, field]),
      ),
    [table, roleKey],
  );
  const options = useMemo(
    () =>
      Array.from(fieldsByName.values(), (field) => ({
        value: field.name,
        label: field.display_name,
      })),
    [fieldsByName],
  );
  const value = getColumnRoleValue(table, roleKey);
  const selectedField = value != null ? fieldsByName.get(value) : undefined;

  return (
    <Select
      label={label}
      data={options}
      value={value}
      placeholder={isRequired ? t`Pick a column` : t`None`}
      clearable={!isRequired}
      allowDeselect={!isRequired}
      searchable
      disabled={disabled}
      comboboxProps={{
        middlewares: { flip: true, size: { padding: 6 } },
        position: "bottom-start",
      }}
      leftSection={
        selectedField != null ? <FieldIcon field={selectedField} /> : undefined
      }
      renderOption={(item) => {
        const field = fieldsByName.get(item.option.value);
        return (
          <SelectItem selected={item.option.value === value}>
            <Group align="center" gap="sm">
              {field != null && <FieldIcon field={field} />}
              <span>{item.option.label}</span>
            </Group>
          </SelectItem>
        );
      }}
      className={S.gridLabelInput}
      classNames={{ input: S.input, label: S.label }}
      onChange={(columnName) => onChange(roleKey, columnName)}
    />
  );
}

const FieldIcon = ({ field }: { field: Field }) => (
  <Icon name={getColumnIcon(Lib.legacyColumnTypeInfo(field))} />
);
