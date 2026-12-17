import { useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { skipToken, useGetFieldQuery } from "metabase/api";
import { getColumnIcon } from "metabase/common/utils/columns";
import { RelativeDatePicker } from "metabase/querying/common/components/DatePicker/RelativeDatePicker";
import {
  DATE_PICKER_DIRECTIONS,
  DATE_PICKER_TRUNCATION_UNITS,
} from "metabase/querying/common/constants";
import { getDateFilterDisplayName } from "metabase/querying/common/utils/dates";
import { Icon, Input, Popover, Select } from "metabase/ui";
import * as Lib from "metabase-lib";
import type {
  Field,
  Table,
  TableRequiredFilterDefault,
} from "metabase-types/api";

import { useRequiredFilterUpdateHandlers } from "./use-required-filter-update-handlers";
import {
  type RequiredFieldState,
  getPickerValue,
  getRequiredFieldState,
  getSelectableFields,
  getStoredDefault,
  hasDefaultValue,
} from "./utils";

const NONE = "none";

const AVAILABLE_DIRECTIONS = DATE_PICKER_DIRECTIONS.filter(
  (direction) => direction !== "current",
);

type RowClassNames = { input?: string; label?: string };

interface Props {
  table: Table;
  disabled?: boolean;
  /** Passed to each row, as the other metadata inputs take them. */
  className?: string;
  classNames?: RowClassNames;
  onUpdate?: () => void;
}

/**
 * The rows that set a table's required field, its default value and its
 * default segment. Each change saves at once.
 */
export function TableRequiredFilterSettings({
  table,
  disabled,
  className,
  classNames,
  onUpdate,
}: Props) {
  const fieldId = table.required_filter_field_id;
  const isFieldInTable = table.fields?.some((field) => field.id === fieldId);
  const { data: inactiveField } = useGetFieldQuery(
    fieldId != null && !isFieldInTable ? { id: fieldId } : skipToken,
  );
  const fieldState = getRequiredFieldState(table, inactiveField);
  const {
    handleFieldChange,
    handleDefaultValueChange,
    handleDefaultSegmentChange,
  } = useRequiredFilterUpdateHandlers({ table, onUpdate });

  const rowProps = { className, classNames, disabled };
  const hasDefaultValueRow =
    (fieldState.type === "on" || fieldState.type === "off") &&
    hasDefaultValue(fieldState.field);

  return (
    <>
      <RequiredFieldSelect
        {...rowProps}
        table={table}
        fieldState={fieldState}
        onChange={handleFieldChange}
      />
      {hasDefaultValueRow && (
        <DefaultValueInput
          {...rowProps}
          value={table.required_filter_default ?? null}
          onChange={handleDefaultValueChange}
        />
      )}
      <Select
        {...rowProps}
        label={t`Default segment`}
        allowDeselect={false}
        data={[
          { value: NONE, label: t`No default segment` },
          ...(table.segments ?? []).map((segment) => ({
            value: String(segment.id),
            label: segment.name,
          })),
        ]}
        value={
          table.default_segment_id != null
            ? String(table.default_segment_id)
            : NONE
        }
        leftSection={
          table.default_segment_id != null ? <Icon name="segment" /> : undefined
        }
        onChange={(value) =>
          handleDefaultSegmentChange(
            value == null || value === NONE ? null : Number(value),
          )
        }
      />
    </>
  );
}

interface RowProps {
  className?: string;
  classNames?: RowClassNames;
  disabled?: boolean;
}

interface RequiredFieldSelectProps extends RowProps {
  table: Table;
  fieldState: RequiredFieldState;
  onChange: (field: Field | null) => void;
}

function RequiredFieldSelect({
  table,
  fieldState,
  onChange,
  ...rowProps
}: RequiredFieldSelectProps) {
  const fields = getSelectableFields(table);
  const { value, placeholder, error, icon } = match(fieldState)
    .with({ type: "none" }, () => ({
      value: NONE,
      placeholder: undefined,
      error: undefined,
      icon: undefined,
    }))
    .with({ type: "unresolved" }, () => ({
      value: null,
      placeholder: undefined,
      error: undefined,
      icon: undefined,
    }))
    .with({ type: "on" }, ({ field }) => ({
      value: String(field.id),
      placeholder: undefined,
      error: undefined,
      icon: getFieldIcon(field),
    }))
    .with({ type: "off" }, ({ field, reason }) => {
      const name = field.display_name;
      return {
        value: null,
        ...match(reason)
          .with("inactive", () => ({
            placeholder: t`${name} (inactive)`,
            error: t`${name} is inactive, so this rule is off`,
          }))
          .with("sensitive", () => ({
            placeholder: t`${name} (sensitive)`,
            error: t`${name} is sensitive, so this rule is off`,
          }))
          .with("retired", () => ({
            placeholder: t`${name} (retired)`,
            error: t`${name} is retired, so this rule is off`,
          }))
          .exhaustive(),
        icon: undefined,
      };
    })
    .exhaustive();

  return (
    <Select
      {...rowProps}
      label={t`Required field`}
      data={[
        { value: NONE, label: t`No required field` },
        ...fields.map((field) => ({
          value: String(field.id),
          label: field.display_name,
        })),
      ]}
      value={value}
      placeholder={placeholder}
      error={error}
      leftSection={icon ? <Icon name={icon} /> : undefined}
      searchable
      allowDeselect={false}
      onChange={(value) =>
        onChange(fields.find((field) => String(field.id) === value) ?? null)
      }
    />
  );
}

function getFieldIcon(field: Field) {
  return getColumnIcon(Lib.legacyColumnTypeInfo(field));
}

interface DefaultValueInputProps extends RowProps {
  value: TableRequiredFilterDefault | null;
  onChange: (value: TableRequiredFilterDefault | null) => void;
}

function DefaultValueInput({
  value,
  className,
  classNames,
  disabled,
  onChange,
}: DefaultValueInputProps) {
  const [isOpen, setIsOpen] = useState(false);
  const pickerValue = value != null ? getPickerValue(value) : undefined;
  const canClear = value != null && !disabled;

  return (
    <Input.Wrapper
      className={className}
      classNames={{ label: classNames?.label }}
      label={t`Default value`}
    >
      <Popover
        opened={isOpen}
        disabled={disabled}
        position="bottom-start"
        onChange={setIsOpen}
      >
        <Popover.Target>
          <Input
            className={classNames?.input}
            component="button"
            type="button"
            aria-label={t`Default value`}
            disabled={disabled}
            pointer
            leftSection={<Icon name="calendar" />}
            rightSection={
              canClear ? (
                <Input.ClearButton
                  c="text-secondary"
                  aria-label={t`Clear`}
                  onClick={() => onChange(null)}
                />
              ) : undefined
            }
            rightSectionPointerEvents="all"
            onClick={() => setIsOpen(!isOpen)}
          >
            {pickerValue ? (
              getDateFilterDisplayName(pickerValue)
            ) : (
              <Input.Placeholder>{t`No default value`}</Input.Placeholder>
            )}
          </Input>
        </Popover.Target>
        <Popover.Dropdown>
          <RelativeDatePicker
            value={pickerValue}
            availableUnits={[...DATE_PICKER_TRUNCATION_UNITS]}
            availableDirections={AVAILABLE_DIRECTIONS}
            onChange={(nextValue) => {
              setIsOpen(false);
              onChange(getStoredDefault(nextValue));
            }}
            onBack={() => setIsOpen(false)}
          />
        </Popover.Dropdown>
      </Popover>
    </Input.Wrapper>
  );
}
