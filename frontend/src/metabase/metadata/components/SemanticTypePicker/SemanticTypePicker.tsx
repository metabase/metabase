import { useMemo } from "react";
import { t } from "ttag";
import _ from "underscore";

import { FIELD_SEMANTIC_TYPES } from "metabase/common/utils/fields";
import { Select, type SelectProps } from "metabase/ui";
import type { Field } from "metabase-types/api";

import { getCompatibleSemanticTypes } from "./utils";

const NO_SEMANTIC_TYPE = null;
const NO_SEMANTIC_TYPE_STRING = "null";

// Only the type-classification properties of `Field` are read; widening to
// this minimal shape lets callers pass normalized/stub shapes without casting.
export type SemanticTypePickerField = {
  base_type?: Field["base_type"];
  effective_type?: Field["effective_type"];
};

interface Props extends Omit<SelectProps, "data" | "value" | "onChange"> {
  field: SemanticTypePickerField;
  value: string | null;
  onChange: (value: string | null) => void;
  /**
   * The type that applies when `value` is null, shown as the placeholder.
   * With it, the picker is cleared with a button and has no option for "none".
   */
  inheritedValue?: string | null;
}

export const SemanticTypePicker = ({
  comboboxProps,
  field,
  value,
  inheritedValue,
  onChange,
  ...props
}: Props) => {
  const canInherit = inheritedValue !== undefined;
  const data = useMemo(
    () => getData({ field, value, hasEmptyOption: !canInherit }),
    [field, value, canInherit],
  );

  const handleChange = (value: string | null) => {
    const parsedValue = parseValue(value);
    onChange(parsedValue);
  };

  return (
    <Select<string | null>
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
      nothingFoundMessage={t`Didn't find any results`}
      clearable={canInherit}
      placeholder={
        canInherit
          ? getSemanticTypeName(inheritedValue)
          : t`Select a semantic type`
      }
      searchable
      value={canInherit ? value : stringifyValue(value)}
      onChange={handleChange}
      {...props}
    />
  );
};

function parseValue(value: string | null): string | null {
  return value === NO_SEMANTIC_TYPE_STRING ? NO_SEMANTIC_TYPE : value;
}

function stringifyValue(value: string | null): string {
  return value === NO_SEMANTIC_TYPE ? NO_SEMANTIC_TYPE_STRING : value;
}

function getSemanticTypeName(value: string | null): string {
  const semanticType = FIELD_SEMANTIC_TYPES.find(({ id }) => id === value);
  return semanticType?.name ?? t`No semantic type`;
}

function getData({
  field,
  value,
  hasEmptyOption,
}: Pick<Props, "field" | "value"> & { hasEmptyOption: boolean }) {
  const options = getCompatibleSemanticTypes(field, value)
    .map((option) => ({
      label: option.name,
      value: stringifyValue(option.id),
      section: option.section,
      icon: option.icon,
    }))
    .concat(
      hasEmptyOption
        ? [
            {
              label: t`No semantic type`,
              value: stringifyValue(NO_SEMANTIC_TYPE),
              section: t`Other`,
              icon: "empty" as const,
            },
          ]
        : [],
    );

  const data = Object.entries(_.groupBy(options, "section")).map(
    ([group, items]) => ({ group, items }),
  );

  return data;
}
