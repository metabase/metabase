import { match } from "ts-pattern";
import { t } from "ttag";

import type { SegmentedControlItem } from "metabase/ui";
import { ChartSettingToggle } from "metabase/visualizations/components/settings/ChartSettingToggle";
import type * as LibAnalysis from "metabase-lib/analysis";
import type {
  CohortsLines,
  CohortsReturnRule,
  CohortsValues,
  CohortsView,
  CohortsXAxis,
  ProductAnalysisGranularity,
} from "metabase-types/api";

import { getCohortsLayout } from "../analyses/cohorts-layout";
import type { SetupSettingsProps } from "../analyses/types";

import { SegmentedControlWidget } from "./SegmentedControlWidget";
import { SetupSetting } from "./SetupSetting";
import { EventDefinitionWidget } from "./event-definition/EventDefinitionWidget";

export const getOffsetTitle = (granularity: ProductAnalysisGranularity) =>
  match(granularity)
    .with("day", () => t`Days since start`)
    .with("week", () => t`Weeks since start`)
    .with("month", () => t`Months since start`)
    .exhaustive();

type ReturnRuleLabels = Record<CohortsReturnRule, string>;

const getReturnRuleLabels = (granularity: ProductAnalysisGranularity) =>
  match(granularity)
    .returnType<ReturnRuleLabels>()
    .with("day", () => ({
      exactly: t`In that day`,
      "or-later": t`In that day or later`,
    }))
    .with("week", () => ({
      exactly: t`In that week`,
      "or-later": t`In that week or later`,
    }))
    .with("month", () => ({
      exactly: t`In that month`,
      "or-later": t`In that month or later`,
    }))
    .exhaustive();

const getReturnRuleItems = (
  granularity: ProductAnalysisGranularity,
): SegmentedControlItem<CohortsReturnRule>[] => {
  const labels = getReturnRuleLabels(granularity);
  return [
    { label: labels.exactly, value: "exactly" },
    { label: labels["or-later"], value: "or-later" },
  ];
};

const getViewItems = (): SegmentedControlItem<CohortsView>[] => [
  { label: t`Table`, value: "table" },
  { label: t`Retention curves`, value: "curves" },
];

const getLinesItems = (): SegmentedControlItem<CohortsLines>[] => [
  { label: t`Each cohort`, value: "each" },
  { label: t`Average`, value: "average" },
];

const getXAxisItems = (
  granularity: ProductAnalysisGranularity,
): SegmentedControlItem<CohortsXAxis>[] => [
  { label: getOffsetTitle(granularity), value: "since-start" },
  { label: t`Date`, value: "date" },
];

const getValuesItems = (): SegmentedControlItem<CohortsValues>[] => [
  { label: t`Percentages`, value: "percent" },
  { label: t`Counts`, value: "count" },
];

// Without both ends, the planner always ends the table at the last period
// that has an event, whatever the setting says.
const hasDateRangeBounds = (dateRange: LibAnalysis.AnalysisDateRange) =>
  dateRange.type === "relative" ||
  dateRange.operator === "=" ||
  dateRange.operator === "between";

/** What the setup panel shows for a Cohorts analysis. */
export const CohortsSetupSettings = ({
  info,
  eventQuery,
  onChange,
}: SetupSettingsProps<"cohorts">) => {
  const { canPickLines, canPickXAxis } = getCohortsLayout(info);
  return (
    <>
      <SetupSetting
        id="cohorts.start"
        title={t`What marks the start of a cohort?`}
      >
        <EventDefinitionWidget
          id="cohorts.start"
          value={info["cohorts.start"]}
          eventQuery={eventQuery}
          emptyLabel={t`Any event`}
          onChange={(event) => onChange({ "cohorts.start": event })}
        />
      </SetupSetting>
      <SetupSetting
        id="cohorts.return"
        title={t`What do they have to do to count as returning?`}
      >
        <EventDefinitionWidget
          id="cohorts.return"
          value={info["cohorts.return"]}
          eventQuery={eventQuery}
          emptyLabel={t`Any event`}
          onChange={(event) => onChange({ "cohorts.return": event })}
        />
      </SetupSetting>
      <SetupSetting id="cohorts.view" title={t`How to display the cohorts`}>
        <SegmentedControlWidget
          id="cohorts.view"
          value={info["cohorts.view"]}
          data={getViewItems()}
          onChange={(view) => onChange({ "cohorts.view": view })}
        />
      </SetupSetting>
      {canPickLines && (
        <SetupSetting
          id="cohorts.lines"
          title={t`Which lines do you want to see?`}
        >
          <SegmentedControlWidget
            id="cohorts.lines"
            value={info["cohorts.lines"]}
            data={getLinesItems()}
            onChange={(lines) => onChange({ "cohorts.lines": lines })}
          />
        </SetupSetting>
      )}
      {canPickXAxis && (
        <SetupSetting id="cohorts.x_axis" title={t`X-axis`}>
          <SegmentedControlWidget
            id="cohorts.x_axis"
            value={info["cohorts.x_axis"]}
            data={getXAxisItems(info.granularity)}
            onChange={(xAxis) => onChange({ "cohorts.x_axis": xAxis })}
          />
        </SetupSetting>
      )}
      <SetupSetting
        id="cohorts.values"
        title={t`What value do you want to see?`}
      >
        <SegmentedControlWidget
          id="cohorts.values"
          value={info["cohorts.values"]}
          data={getValuesItems()}
          onChange={(values) => onChange({ "cohorts.values": values })}
        />
      </SetupSetting>
    </>
  );
};

/** What the setup panel's Advanced tab shows for a Cohorts analysis. */
export const CohortsAdvancedSettings = ({
  info,
  onChange,
}: SetupSettingsProps<"cohorts">) => (
  <>
    <SetupSetting
      id="cohorts.return_rule"
      title={t`Counts as retained if they return…`}
    >
      <SegmentedControlWidget
        id="cohorts.return_rule"
        value={info["cohorts.return_rule"]}
        data={getReturnRuleItems(info.granularity)}
        onChange={(returnRule) =>
          onChange({ "cohorts.return_rule": returnRule })
        }
      />
    </SetupSetting>
    {hasDateRangeBounds(info.date_range) && (
      <SetupSetting
        id="cohorts.show_empty_periods"
        title={t`Show periods after the last event`}
        hint={t`The table ends at the last period that has any event. Turn this on to show the periods up to the end of the date range.`}
        inline
      >
        <ChartSettingToggle
          id="cohorts.show_empty_periods"
          value={info["cohorts.show_empty_periods"]}
          onChange={(showEmptyPeriods) =>
            onChange({ "cohorts.show_empty_periods": showEmptyPeriods })
          }
        />
      </SetupSetting>
    )}
  </>
);
