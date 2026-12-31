import { useId, useMemo, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { skipToken, useGetFieldQuery } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { ForwardRefLink } from "metabase/common/components/Link";
import { getColumnIcon } from "metabase/common/utils/columns";
import { useMetadataProviderUnfiltered } from "metabase/metadata-store";
import { RelativeDatePicker } from "metabase/querying/common/components/DatePicker/RelativeDatePicker";
import {
  DATE_PICKER_DIRECTIONS,
  DATE_PICKER_TRUNCATION_UNITS,
} from "metabase/querying/common/constants";
import { FilterPickerBody } from "metabase/querying/filters/components/FilterPicker";
import {
  Anchor,
  Box,
  Button,
  Flex,
  Group,
  Icon,
  Input,
  Loader,
  Popover,
  Select,
  Stack,
  Text,
  rem,
} from "metabase/ui";
import * as Lib from "metabase-lib";
import type {
  Field,
  Segment,
  SegmentId,
  Table,
  TableRequiredFilterDefault,
} from "metabase-types/api";

import { useRequiredFilterUpdateHandlers } from "./use-required-filter-update-handlers";
import {
  type RequiredFieldState,
  type TableFieldQueryContext,
  getDefaultValueDisplayName,
  getPickerValue,
  getRequiredFieldState,
  getSelectableFields,
  getStoredDefault,
  getStoredFilterDefault,
  getTableFieldQueryContext,
  isRelativeDateField,
} from "./utils";

const NONE = "none";

const AVAILABLE_DIRECTIONS = DATE_PICKER_DIRECTIONS.filter(
  (direction) => direction !== "current",
);

interface TableRequiredFilterSettingsProps {
  table: Table;
  disabled?: boolean;
  createSegmentHref?: string;
  onCreateSegmentClick?: () => void;
  onUpdate?: () => void;
}

/**
 * Controls that set a table's required field, optional default value, and
 * default segment. Each change saves at once.
 */
export function TableRequiredFilterSettings({
  table,
  disabled = false,
  createSegmentHref,
  onCreateSegmentClick,
  onUpdate,
}: TableRequiredFilterSettingsProps) {
  const fieldId = table.required_filter_field_id;
  const isFieldInTable = table.fields?.some((field) => field.id === fieldId);
  const {
    currentData: missingField,
    error: missingFieldError,
    isFetching: isMissingFieldFetching,
    refetch: refetchMissingField,
  } = useGetFieldQuery(
    fieldId != null && !isFieldInTable ? { id: fieldId } : skipToken,
  );
  const fieldState = getRequiredFieldState(table, {
    data: missingField,
    error: isMissingFieldFetching ? undefined : missingFieldError,
  });
  const {
    isUpdating,
    handleFieldChange,
    handleDefaultValueChange,
    handleDefaultSegmentChange,
  } = useRequiredFilterUpdateHandlers({ table, onUpdate });

  const hasDefaultValueRow =
    fieldState.type === "on" || fieldState.type === "off";
  const segments = useMemo(() => table.segments ?? [], [table.segments]);

  return (
    <Stack gap="xl">
      <Stack gap={0}>
        <RequiredFieldSelect
          table={table}
          fieldState={fieldState}
          disabled={disabled}
          isUpdating={isUpdating}
          onChange={handleFieldChange}
          onRetry={refetchMissingField}
        />
        {hasDefaultValueRow && (
          <>
            <Flex ml={rem(12)}>
              <Icon
                name="sub_input"
                width={2}
                height={16}
                color="border-neutral"
                aria-hidden
              />
            </Flex>
            <Box pl="lg">
              <DefaultValueInput
                key={fieldState.field.id}
                table={table}
                field={fieldState.field}
                disabled={disabled}
                isUpdating={isUpdating}
                value={table.required_filter_default ?? null}
                onChange={handleDefaultValueChange}
              />
            </Box>
          </>
        )}
      </Stack>

      <DefaultSegmentSelect
        segments={segments}
        selectedSegmentId={table.default_segment_id ?? null}
        disabled={disabled}
        isUpdating={isUpdating}
        createSegmentHref={createSegmentHref}
        onCreateSegmentClick={onCreateSegmentClick}
        onChange={handleDefaultSegmentChange}
      />
    </Stack>
  );
}

interface RequiredFieldSelectProps {
  table: Table;
  fieldState: RequiredFieldState;
  disabled: boolean;
  isUpdating: boolean;
  onChange: (field: Field | null) => void;
  onRetry: () => void;
}

function RequiredFieldSelect({
  table,
  fieldState,
  disabled,
  isUpdating,
  onChange,
  onRetry,
}: RequiredFieldSelectProps) {
  const fields = useMemo(() => getSelectableFields(table), [table]);
  const selectData = useMemo(
    () => [
      { value: NONE, label: t`No required field` },
      ...fields.map((field) => ({
        value: String(field.id),
        label: field.display_name,
      })),
    ],
    [fields],
  );
  const { value, placeholder, error, loadErrorMessage, icon, isLoading } =
    getRequiredFieldSelectDisplay(fieldState);

  return (
    <Box>
      <Select
        disabled={disabled || isLoading}
        readOnly={isUpdating}
        aria-busy={isUpdating || undefined}
        label={t`Required field`}
        description={t`New questions on this table must filter on this field. Existing questions are not changed.`}
        data={selectData}
        value={value}
        placeholder={placeholder}
        error={error}
        leftSection={icon ? <Icon name={icon} /> : undefined}
        rightSection={isLoading ? <Loader size="xs" /> : undefined}
        searchable
        allowDeselect={false}
        onChange={(nextValue) => {
          onChange(
            fields.find((field) => String(field.id) === nextValue) ?? null,
          );
        }}
      />
      {loadErrorMessage !== undefined && (
        <Group role="alert" gap="xs" mt="xs" align="center">
          <Text size="sm" c="feedback-negative">
            {loadErrorMessage}
          </Text>
          <Button variant="subtle" size="compact-sm" onClick={onRetry}>
            {t`Retry`}
          </Button>
        </Group>
      )}
    </Box>
  );
}

type RequiredFieldSelectDisplay = {
  value: string | null;
  placeholder?: string;
  error?: string;
  loadErrorMessage?: string;
  icon?: ReturnType<typeof getFieldIcon>;
  isLoading: boolean;
};

function getRequiredFieldSelectDisplay(
  fieldState: RequiredFieldState,
): RequiredFieldSelectDisplay {
  const defaults: RequiredFieldSelectDisplay = {
    value: null,
    isLoading: false,
  };

  return {
    ...defaults,
    ...match<RequiredFieldState, Partial<RequiredFieldSelectDisplay>>(
      fieldState,
    )
      .with({ type: "none" }, () => ({ value: NONE }))
      .with({ type: "loading" }, () => ({
        placeholder: t`Loading…`,
        isLoading: true,
      }))
      .with({ type: "error" }, ({ error: loadError }) => ({
        placeholder: t`Unable to load required field`,
        loadErrorMessage: getErrorMessage(
          loadError,
          t`Could not load required field`,
        ),
      }))
      .with({ type: "on" }, ({ field }) => ({
        value: String(field.id),
        icon: getFieldIcon(field),
      }))
      .with({ type: "off" }, ({ field, reason }) => {
        const name = field.display_name;
        return match(reason)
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
          .exhaustive();
      })
      .exhaustive(),
  };
}

function getFieldIcon(field: Field) {
  return getColumnIcon(Lib.legacyColumnTypeInfo(field));
}

interface DefaultValueInputProps {
  table: Table;
  field: Field;
  disabled: boolean;
  isUpdating: boolean;
  value: TableRequiredFilterDefault | null;
  onChange: (value: TableRequiredFilterDefault | null) => void;
}

function DefaultValueInput({
  table,
  field,
  disabled,
  isUpdating,
  value,
  onChange,
}: DefaultValueInputProps) {
  const [isOpen, setIsOpen] = useState(false);
  const labelId = useId();
  const valueId = useId();
  const isRelativeDate = isRelativeDateField(field);
  const metadataProvider = useMetadataProviderUnfiltered(table.db_id);
  const queryContext = useMemo(
    () => getTableFieldQueryContext(table, field, metadataProvider),
    [table, field, metadataProvider],
  );
  const displayName =
    value !== null
      ? getDefaultValueDisplayName(value, queryContext)
      : undefined;
  const canClear = value !== null && !disabled && !isUpdating;
  const canOpen = !disabled && !isUpdating && queryContext !== undefined;
  const isDropdownOpen = isOpen && canOpen;
  const leftIcon = isRelativeDate
    ? "calendar"
    : (getFieldIcon(field) ?? "filter");

  const handleSelectDefault = (nextDefault: TableRequiredFilterDefault) => {
    setIsOpen(false);
    onChange(nextDefault);
  };

  return (
    <Input.Wrapper
      label={t`Default value (optional)`}
      description={t`People can change this value, but they can't remove the filter. Without a default, they'll need to choose a value before running a question.`}
      labelProps={{
        id: labelId,
        c: disabled ? "text-disabled" : undefined,
      }}
    >
      <Popover
        opened={isDropdownOpen}
        disabled={!canOpen}
        trapFocus={isRelativeDate}
        returnFocus
        position="bottom-start"
        onChange={setIsOpen}
      >
        <Popover.Target>
          <Input
            component="button"
            type="button"
            disabled={disabled}
            aria-labelledby={`${labelId} ${valueId}`}
            aria-disabled={!canOpen || undefined}
            aria-busy={isUpdating || undefined}
            pointer={canOpen}
            leftSection={<Icon name={leftIcon} />}
            rightSection={
              canClear ? (
                <Input.ClearButton
                  c="text-secondary"
                  aria-label={t`Clear default value`}
                  onClick={(event) => {
                    event.stopPropagation();
                    setIsOpen(false);
                    onChange(null);
                  }}
                />
              ) : undefined
            }
            rightSectionPointerEvents="all"
            onClick={() => {
              if (canOpen) {
                setIsOpen(!isOpen);
              }
            }}
          >
            <span id={valueId}>
              {displayName !== undefined ? (
                displayName
              ) : (
                <Input.Placeholder>{t`No default value`}</Input.Placeholder>
              )}
            </span>
          </Input>
        </Popover.Target>
        <Popover.Dropdown p={isRelativeDate ? undefined : 0}>
          {queryContext !== undefined &&
            (isRelativeDate ? (
              <RelativeDateDefaultPicker
                value={value}
                queryContext={queryContext}
                displayName={displayName}
                onChange={handleSelectDefault}
                onClose={() => setIsOpen(false)}
              />
            ) : (
              <FilterDefaultPicker
                value={value}
                queryContext={queryContext}
                onChange={handleSelectDefault}
              />
            ))}
        </Popover.Dropdown>
      </Popover>
    </Input.Wrapper>
  );
}

interface RelativeDateDefaultPickerProps {
  value: TableRequiredFilterDefault | null;
  queryContext: TableFieldQueryContext;
  displayName?: string;
  onChange: (value: TableRequiredFilterDefault) => void;
  onClose: () => void;
}

function RelativeDateDefaultPicker({
  value,
  queryContext,
  displayName,
  onChange,
  onClose,
}: RelativeDateDefaultPickerProps) {
  const pickerValue =
    value !== null ? getPickerValue(value, queryContext) : undefined;
  const isUnsupportedValue = value !== null && pickerValue === undefined;

  return (
    <>
      {isUnsupportedValue && (
        <Text size="xs" c="text-secondary" mb="sm">
          {t`Current default (${displayName}) uses a unit this picker cannot edit. Pick a new range to replace it or clear it.`}
        </Text>
      )}
      <RelativeDatePicker
        value={pickerValue}
        availableUnits={DATE_PICKER_TRUNCATION_UNITS}
        availableDirections={AVAILABLE_DIRECTIONS}
        onChange={(nextValue) => onChange(getStoredDefault(nextValue))}
        onBack={onClose}
      />
    </>
  );
}

interface FilterDefaultPickerProps {
  value: TableRequiredFilterDefault | null;
  queryContext: TableFieldQueryContext;
  onChange: (value: TableRequiredFilterDefault) => void;
}

function FilterDefaultPicker({
  value,
  queryContext,
  onChange,
}: FilterDefaultPickerProps) {
  const [pickerError, setPickerError] = useState<string | null>(null);
  const existingFilterClause = useMemo(
    () =>
      value !== null
        ? (Lib.requiredFilterDefaultClause(queryContext.column, value) ??
          undefined)
        : undefined,
    [value, queryContext],
  );
  const isUneditableValue =
    value !== null && existingFilterClause === undefined;

  const handleFilterClauseChange = (clause: Lib.ExpressionClause) => {
    const nextDefault = getStoredFilterDefault(queryContext.query, 0, clause);
    if (nextDefault !== null) {
      onChange(nextDefault);
    } else {
      setPickerError(t`This filter value cannot be saved as a default value.`);
    }
  };

  return (
    <>
      {isUneditableValue && (
        <Text size="xs" c="text-secondary" px="md" pt="sm" maw={rem(380)}>
          {t`Current default cannot be edited by this picker. Pick a new value to replace it or clear it.`}
        </Text>
      )}
      {pickerError !== null && (
        <Text
          role="alert"
          size="xs"
          c="feedback-negative"
          px="md"
          pt="sm"
          maw={rem(380)}
        >
          {pickerError}
        </Text>
      )}
      <FilterPickerBody
        query={queryContext.query}
        stageIndex={0}
        column={queryContext.column}
        filter={existingFilterClause}
        isNew={existingFilterClause === undefined}
        allowMultiColumnOperators={false}
        onChange={handleFilterClauseChange}
      />
    </>
  );
}

interface DefaultSegmentSelectProps {
  segments: Segment[];
  selectedSegmentId: SegmentId | null;
  disabled: boolean;
  isUpdating: boolean;
  createSegmentHref?: string;
  onCreateSegmentClick?: () => void;
  onChange: (segmentId: SegmentId | null) => void;
}

function DefaultSegmentSelect({
  segments,
  selectedSegmentId,
  disabled,
  isUpdating,
  createSegmentHref,
  onCreateSegmentClick,
  onChange,
}: DefaultSegmentSelectProps) {
  const hasSelectedSegment =
    selectedSegmentId !== null &&
    segments.some((segment) => segment.id === selectedSegmentId);
  const hasUnavailableSelectedSegment =
    selectedSegmentId !== null && !hasSelectedSegment;
  const hasNoSegments = segments.length === 0;
  const selectData = useMemo(
    () => [
      { value: NONE, label: t`No default segment` },
      ...segments.map((segment) => ({
        value: String(segment.id),
        label: segment.name,
      })),
    ],
    [segments],
  );

  const description = hasNoSegments ? (
    <>
      <span>
        {t`New questions start with this segment. People can remove it.`}
      </span>{" "}
      <span>{t`This table has no segments yet.`}</span>
    </>
  ) : (
    t`New questions start with this segment. People can remove it.`
  );

  const createSegmentLink =
    hasNoSegments && createSegmentHref !== undefined ? (
      <Anchor
        component={ForwardRefLink}
        to={createSegmentHref}
        size="sm"
        onClick={onCreateSegmentClick}
      >
        {t`Create a segment`}
      </Anchor>
    ) : null;

  if (hasNoSegments && selectedSegmentId === null) {
    return (
      <Input.Wrapper
        labelElement="div"
        label={t`Default segment`}
        description={description}
        labelProps={{
          c: disabled ? "text-disabled" : undefined,
        }}
      >
        {createSegmentLink}
      </Input.Wrapper>
    );
  }

  const selectValue = hasUnavailableSelectedSegment
    ? null
    : (selectedSegmentId?.toString() ?? NONE);

  return (
    <Box>
      <Select
        disabled={disabled}
        readOnly={isUpdating}
        aria-busy={isUpdating || undefined}
        label={t`Default segment`}
        description={description}
        searchable
        allowDeselect={false}
        nothingFoundMessage={t`No matching segments`}
        data={selectData}
        value={selectValue}
        placeholder={
          hasUnavailableSelectedSegment ? t`Unavailable segment` : undefined
        }
        leftSection={hasSelectedSegment ? <Icon name="segment" /> : undefined}
        onChange={(nextValue) => {
          onChange(
            nextValue === null || nextValue === NONE ? null : Number(nextValue),
          );
        }}
      />
      {createSegmentLink !== null && <Box mt="xs">{createSegmentLink}</Box>}
    </Box>
  );
}
