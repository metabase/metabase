import type { ReactNode } from "react";
import { useMemo, useState } from "react";
import { P, match } from "ts-pattern";
import { t } from "ttag";

import { dayjs } from "metabase/dayjs";
import { FILTER_WIDTH } from "metabase/monitor/constants";
import { getOperatorDefaultValue } from "metabase/querying/common/components/DatePicker/SpecificDatePicker/utils";
import type {
  DatePickerOperator,
  RelativeIntervalDirection,
} from "metabase/querying/common/types";
import { getDateFilterDisplayName } from "metabase/querying/common/utils/dates";
import { DateAllOptionsWidget } from "metabase/querying/parameters/components/DateAllOptionsWidget";
import {
  deserializeDateParameterValue,
  serializeDateParameterValue,
} from "metabase/querying/parameters/utils/parsing";
import { useSetting } from "metabase/settings";
import { Flex, Icon, Popover, Select } from "metabase/ui";

const DATE_OPERATORS: DatePickerOperator[] = ["=", ">", "<", "between"];
const RELATIVE_DIRECTIONS: RelativeIntervalDirection[] = ["past", "current"];
const SPECIFIC_TYPE_VALUE = "__date_filter_specific__" as const;
const RELATIVE_TYPE_VALUE = "__date_filter_relative__" as const;

type ActiveDropdown = "default" | "specific" | "relative";

const CUSTOM_RANGE_DEFAULT: Record<
  Exclude<ActiveDropdown, "default">,
  string
> = {
  specific: serializeDateParameterValue(getOperatorDefaultValue("between")),
  relative: "past30days~",
};

type MonitorDateFilterProps = {
  value: string | null;
  onChange: (val: string) => void;
  width: number;
};

function getShortcutStartDate(value: string): dayjs.Dayjs | null {
  const parsed = deserializeDateParameterValue(value);
  if (parsed?.type !== "relative") {
    return null;
  }
  return dayjs()
    .add(parsed.offsetValue ?? 0, parsed.offsetUnit ?? "day")
    .add(Math.min(parsed.value, 0), parsed.unit)
    .startOf(parsed.unit);
}

function MonitorDateFilter({ value, onChange, width }: MonitorDateFilterProps) {
  const [activeDropdown, setActiveDropdown] =
    useState<ActiveDropdown>("default");
  const retentionDays = useSetting("ai-usage-max-retention-days");
  const retentionCutoff = useMemo(
    () =>
      retentionDays == null
        ? null
        : dayjs().subtract(retentionDays, "day").startOf("day"),
    [retentionDays],
  );
  const todayCutoff = useMemo(() => dayjs().endOf("day"), []);

  // `~` includes the current period by incrementing the day count, so `pastNdays~` spans N+1 days.
  // To get an N-day window ending today, use `past(N-1)days~`.
  const data = useMemo(() => {
    const withinRetention = (item: { value: string }) =>
      !retentionCutoff ||
      !getShortcutStartDate(item.value)?.isBefore(retentionCutoff);

    // Mantine keys each group by its name, so the names must be unique. The
    // dropdown hides them, which is why they are not translated.
    return [
      {
        group: "days",
        items: [
          { label: t`Today`, value: "thisday" },
          { label: t`Yesterday`, value: "past1days" },
          { label: t`Last 7 days`, value: "past6days~" },
          { label: t`Last 30 days`, value: "past29days~" },
        ].filter(withinRetention),
      },
      {
        group: "months",
        items: [
          { label: t`Previous month`, value: "past1months" },
          { label: t`Previous 3 months`, value: "past3months" },
          { label: t`Previous 12 months`, value: "past12months" },
        ].filter(withinRetention),
      },
      {
        group: "custom range",
        items: [
          { label: t`Fixed date range…`, value: SPECIFIC_TYPE_VALUE },
          { label: t`Relative date range…`, value: RELATIVE_TYPE_VALUE },
        ],
      },
    ].filter((group) => group.items.length > 0);
  }, [retentionCutoff]);

  // when `value` is a specific / relative range, we want to show the item
  // as highlighted and make sure the correct value is populated in the inner
  // dropdowns, all while presenting this as the expanded time range to the user
  // in the input label (e.g. March 15 2026 - March 19 2026)
  const parsedValue = value ? deserializeDateParameterValue(value) : null;
  const isKnownItem =
    value != null &&
    data.some((group) => group.items.some((item) => item.value === value));

  const selectValue = match({
    hasValue: value != null,
    isKnownItem,
    parsedType: parsedValue?.type,
  })
    .with({ hasValue: false }, () => null)
    .with({ isKnownItem: true }, () => value)
    .with({ parsedType: "specific" }, () => SPECIFIC_TYPE_VALUE)
    .with({ parsedType: "relative" }, () => RELATIVE_TYPE_VALUE)
    .otherwise(() => null);

  const customDisplayName =
    !isKnownItem && parsedValue
      ? (getDateFilterDisplayName(parsedValue) ?? undefined)
      : undefined;
  const displayLabel =
    customDisplayName ??
    data
      .flatMap((group) => group.items)
      .find((item) => item.value === selectValue)?.label;

  const handleSelect = (val: string | null) => {
    match(val)
      .with(SPECIFIC_TYPE_VALUE, () => setActiveDropdown("specific"))
      .with(RELATIVE_TYPE_VALUE, () => setActiveDropdown("relative"))
      .with(P.string, onChange)
      .with(null, () => {})
      .exhaustive();
  };

  const customRangeValue = match({
    activeDropdown,
    parsedType: parsedValue?.type,
  })
    .with({ activeDropdown: "default" }, () => null)
    .with({ activeDropdown: "specific", parsedType: "specific" }, () => value)
    .with({ activeDropdown: "relative", parsedType: "relative" }, () => value)
    .with({ activeDropdown: "specific" }, () => CUSTOM_RANGE_DEFAULT.specific)
    .with({ activeDropdown: "relative" }, () => CUSTOM_RANGE_DEFAULT.relative)
    .exhaustive();

  return (
    <Popover
      opened={activeDropdown !== "default"}
      onChange={(opened) => {
        if (!opened) {
          setActiveDropdown("default");
        }
      }}
      position="bottom-start"
    >
      <Popover.Target>
        <Select
          data={data}
          value={selectValue}
          searchValue={customDisplayName}
          onChange={() => {}}
          onSearchChange={() => {}}
          onOptionSubmit={handleSelect}
          onDropdownOpen={() => setActiveDropdown("default")}
          w={width}
          bdrs="xs"
          allowDeselect={false}
          leftSection={<Icon name="calendar" />}
          title={displayLabel}
          styles={{ groupLabel: { display: "none" } }}
          data-testid="monitor-filters-date-select"
        />
      </Popover.Target>
      <Popover.Dropdown>
        <DateAllOptionsWidget
          key={activeDropdown}
          value={customRangeValue}
          availableOperators={DATE_OPERATORS}
          availableDirections={RELATIVE_DIRECTIONS}
          minDate={retentionCutoff?.toDate()}
          maxDate={todayCutoff.toDate()}
          onChange={(val) => {
            onChange(val);
            setActiveDropdown("default");
          }}
        />
      </Popover.Dropdown>
    </Popover>
  );
}

type FilterOption = { value: string; label: string };

type SelectFilter = {
  /** `null` when the filter is off. */
  value: string | null;
  options: FilterOption[];
  onChange: (val: string | null) => void;
};

type GroupFilter = SelectFilter & {
  noFilterValue: string;
};

type MonitorFiltersProps = {
  date: string | null;
  onDateChange: (val: string) => void;
  // Each filter shows only when it's passed.
  userFilter?: SelectFilter;
  groupFilter?: GroupFilter;
  tenantFilter?: SelectFilter;
  /** Rendered first, before the Tenant select — for a caller's own filters that lead the bar. */
  leadingFilter?: ReactNode;
  /** Rendered right after the Group select, before User/Date — for a caller-specific filter that
   * belongs grouped with Group rather than after the rest of this shared bar. */
  extraFilter?: ReactNode;
  /** The width of each select, for a page that fits more filters in a row. */
  filterWidth?: number;
};

export function MonitorFilters({
  date,
  onDateChange,
  userFilter,
  groupFilter,
  tenantFilter,
  leadingFilter,
  extraFilter,
  filterWidth = FILTER_WIDTH,
}: MonitorFiltersProps) {
  return (
    <Flex gap="sm" wrap="wrap" align="center">
      {leadingFilter}
      {tenantFilter && (
        <Select
          data={[{ value: "", label: t`All tenants` }, ...tenantFilter.options]}
          value={tenantFilter.value ?? ""}
          onChange={(val) => tenantFilter.onChange(val === "" ? null : val)}
          searchable
          w={filterWidth}
          bdrs="xs"
          aria-label={t`Tenant`}
          data-testid="monitor-filters-tenant-select"
        />
      )}
      {groupFilter && (
        <Select
          placeholder={t`Group`}
          data={groupFilter.options}
          value={groupFilter.value ?? groupFilter.noFilterValue}
          onChange={(val) =>
            groupFilter.onChange(val === groupFilter.noFilterValue ? null : val)
          }
          searchable
          w={filterWidth}
          bdrs="xs"
          aria-label={t`Group`}
          data-testid="monitor-filters-group-select"
        />
      )}
      {extraFilter}
      {userFilter && (
        <Select
          data={[{ value: "", label: t`All users` }, ...userFilter.options]}
          value={userFilter.value ?? ""}
          onChange={(val) => userFilter.onChange(val === "" ? null : val)}
          searchable
          w={filterWidth}
          bdrs="xs"
          aria-label={t`User`}
          data-testid="monitor-filters-user-select"
        />
      )}
      <MonitorDateFilter
        value={date}
        onChange={onDateChange}
        width={filterWidth}
      />
    </Flex>
  );
}
