import { match } from "ts-pattern";
import { t } from "ttag";

import {
  Group,
  Icon,
  type SegmentedControlItem,
  Text,
  Tooltip,
} from "metabase/ui";
import { ChartSettingToggle } from "metabase/visualizations/components/settings/ChartSettingToggle";
import type * as LibAnalysis from "metabase-lib/analysis";
import type {
  CohortsReturnRule,
  ProductAnalysisGranularity,
} from "metabase-types/api";

import type { SetupSettingsProps } from "../analyses/types";

import { SegmentedControlWidget } from "./SegmentedControlWidget";
import { SetupSetting } from "./SetupSetting";
import { EventDefinitionWidget } from "./event-definition/EventDefinitionWidget";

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
}: SetupSettingsProps<"cohorts">) => (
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
      <Group justify="space-between" wrap="nowrap" mb="xl">
        <Group gap="xxs" wrap="nowrap">
          <Text
            component="label"
            htmlFor="cohorts.show_empty_periods"
            fw="bold"
            lh="normal"
          >
            {t`Show periods after the last event`}
          </Text>
          <Tooltip
            label={t`The table ends at the last period that has any event. Turn this on if the data really stops there, for example when a filter leaves out everyone after some date. The zeros after it are then real.`}
          >
            <Icon name="info" size={14} />
          </Tooltip>
        </Group>
        <ChartSettingToggle
          id="cohorts.show_empty_periods"
          value={info["cohorts.show_empty_periods"]}
          onChange={(showEmptyPeriods) =>
            onChange({ "cohorts.show_empty_periods": showEmptyPeriods })
          }
        />
      </Group>
    )}
  </>
);
