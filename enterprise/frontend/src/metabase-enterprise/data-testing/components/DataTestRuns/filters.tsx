import { msgid, ngettext, t } from "ttag";

import { SearchFilterDateDisplay } from "metabase/querying/filters/components/SearchFilterDateDisplay";
import { SearchFilterDatePicker } from "metabase/querying/filters/components/SearchFilterDatePicker";
import type { TestRunsProps } from "metabase/ui";
import type * as Urls from "metabase/urls";
import { DATA_TEST_RUN_STATUSES } from "metabase-types/api";

import { formatDataTestRunStatus } from "../../utils";

type FilterOptions = Omit<Urls.DataTestRunListParams, "page">;

export function getRunFilters(
  { startTime, endTime, statuses }: FilterOptions,
  onChange: (options: FilterOptions) => void,
): TestRunsProps["filters"] {
  const count = statuses?.length ?? 0;
  return {
    startedAt: getTimeFilter(t`Started at`, startTime, (startTime) =>
      onChange({ startTime, endTime, statuses }),
    ),
    endedAt: getTimeFilter(t`Ended at`, endTime, (endTime) =>
      onChange({ startTime, endTime, statuses }),
    ),
    status: {
      values: statuses ?? [],
      displayValue:
        count > 1
          ? ngettext(msgid`${count} status`, `${count} statuses`, count)
          : undefined,
      options: DATA_TEST_RUN_STATUSES.map((status) => ({
        value: status,
        label: formatDataTestRunStatus(status),
      })),
      onChange: (values) =>
        onChange({
          startTime,
          endTime,
          statuses: DATA_TEST_RUN_STATUSES.filter((status) =>
            values.includes(status),
          ),
        }),
    },
  };
}

function getTimeFilter(
  label: string,
  value: string | undefined,
  onChange: (value: string | undefined) => void,
): TestRunsProps["filters"]["startedAt"] {
  return {
    value,
    onChange,
    displayValue: value ? (
      <SearchFilterDateDisplay label={label} value={value} />
    ) : undefined,
    renderPicker: (change) => (
      <SearchFilterDatePicker
        value={value ?? null}
        availableDirections={["past", "current"]}
        onChange={change}
      />
    ),
  };
}
