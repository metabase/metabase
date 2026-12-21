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
import { Flex, Icon, Input, Popover, Select, Stack, rem } from "metabase/ui";
import * as Lib from "metabase-lib";
import type {
  Field,
  Table,
  TableRequiredFilterDefault,
} from "metabase-types/api";

import SubInputIllustration from "../SemanticTypeAndTargetPicker/illustrations/sub-input.svg?component";

import { useRequiredFilterUpdateHandlers } from "./use-required-filter-update-handlers";
import {
  type RequiredFieldState,
  canHaveDefaultValue,
  getPickerValue,
  getRequiredFieldState,
  getSelectableFields,
  getStoredDefault,
} from "./utils";

const NONE = "none";

const AVAILABLE_DIRECTIONS = DATE_PICKER_DIRECTIONS.filter(
  (direction) => direction !== "current",
);

type RowClassNames = { input?: string; label?: string };

interface Props {
  table: Table;
  disabled?: boolean;
  /**
   * `rows` leaves the layout to the classes the caller passes. `stacked` puts
   * a label and a description above each input, and the default value, with
   * no label, under the required field.
   */
  layout?: "rows" | "stacked";
  /** Applied to each row. */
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
  layout = "rows",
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
    canHaveDefaultValue(fieldState.field);

  const isStacked = layout === "stacked";

  const fieldSelect = (
    <RequiredFieldSelect
      {...rowProps}
      table={table}
      fieldState={fieldState}
      description={
        isStacked
          ? t`New questions on this table must filter on this field. Existing questions are not changed.`
          : undefined
      }
      onChange={handleFieldChange}
    />
  );
  const defaultValueInput = hasDefaultValueRow && (
    <DefaultValueInput
      {...rowProps}
      label={isStacked ? undefined : t`Default value`}
      value={table.required_filter_default ?? null}
      onChange={handleDefaultValueChange}
    />
  );
  const segmentSelect = (
    <Select
      {...rowProps}
      label={t`Default segment`}
      description={
        isStacked
          ? t`New questions start with this segment. People can remove it.`
          : undefined
      }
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
  );

  if (isStacked) {
    return (
      <Stack gap="xl">
        <Stack gap={0}>
          {fieldSelect}
          {defaultValueInput && (
            <>
              <Flex ml={rem(12)}>
                <SubInputIllustration />
              </Flex>
              {defaultValueInput}
            </>
          )}
        </Stack>
        {segmentSelect}
      </Stack>
    );
  }

  return (
    <>
      {fieldSelect}
      {defaultValueInput}
      {segmentSelect}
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
  description?: string;
  onChange: (field: Field | null) => void;
}

function RequiredFieldSelect({
  table,
  fieldState,
  description,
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
      description={description}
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
  label?: string;
  value: TableRequiredFilterDefault | null;
  onChange: (value: TableRequiredFilterDefault | null) => void;
}

function DefaultValueInput({
  label,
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
      label={label}
      labelProps={{ c: disabled ? "text-disabled" : undefined }}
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
              <Input.Placeholder c="text-disabled">
                {t`No default value`}
              </Input.Placeholder>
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
