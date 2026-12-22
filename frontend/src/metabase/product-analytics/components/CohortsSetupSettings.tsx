import { match } from "ts-pattern";
import { t } from "ttag";

import type { SegmentedControlItem } from "metabase/ui";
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

/** What the setup panel shows for a Cohorts analysis. */
export const CohortsSetupSettings = ({
  info,
  eventQuery,
  eventNames,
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
        eventNames={eventNames}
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
        eventNames={eventNames}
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
  </>
);
