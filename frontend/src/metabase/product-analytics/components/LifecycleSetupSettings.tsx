import { match } from "ts-pattern";
import { t } from "ttag";

import {
  LIFECYCLE_STATES,
  type LifecycleState,
  type ProductAnalysisGranularity,
} from "metabase-types/api";

import {
  getLifecycleStateColor,
  getLifecycleStateName,
} from "../analyses/lifecycle-states";
import type { SetupSettingsProps } from "../analyses/types";

import { CheckboxCardsWidget } from "./CheckboxCardsWidget";
import { SetupSetting } from "./SetupSetting";
import { EventDefinitionWidget } from "./event-definition/EventDefinitionWidget";

type StateDescriptions = Record<LifecycleState, string>;

const getStateDescriptions = (granularity: ProductAnalysisGranularity) =>
  match(granularity)
    .returnType<StateDescriptions>()
    .with("day", () => ({
      new: t`Active in a given day, and never before.`,
      returning: t`Active in a given day and the previous day.`,
      resurrected: t`Active in the past, but not the previous day.`,
      dormant: t`Inactive one day, but active the day before.`,
    }))
    .with("week", () => ({
      new: t`Active in a given week, and never before.`,
      returning: t`Active in a given week and the previous week.`,
      resurrected: t`Active in the past, but not the previous week.`,
      dormant: t`Inactive one week, but active the week before.`,
    }))
    .with("month", () => ({
      new: t`Active in a given month, and never before.`,
      returning: t`Active in a given month and the previous month.`,
      resurrected: t`Active in the past, but not the previous month.`,
      dormant: t`Inactive one month, but active the month before.`,
    }))
    .exhaustive();

/** What the setup panel shows for a Lifecycle analysis. */
export const LifecycleSetupSettings = ({
  info,
  eventQuery,
  onChange,
}: SetupSettingsProps<"lifecycle">) => {
  const descriptions = getStateDescriptions(info.granularity);
  return (
    <>
      <SetupSetting
        id="lifecycle.active"
        title={t`What event counts as being active?`}
      >
        <EventDefinitionWidget
          id="lifecycle.active"
          value={info["lifecycle.active"]}
          eventQuery={eventQuery}
          emptyLabel={t`Any event`}
          onChange={(event) => onChange({ "lifecycle.active": event })}
        />
      </SetupSetting>
      <SetupSetting id="lifecycle.shown" title={t`Groups to show`}>
        <CheckboxCardsWidget
          id="lifecycle.shown"
          value={info["lifecycle.shown"]}
          options={LIFECYCLE_STATES.map((state) => ({
            value: state,
            label: getLifecycleStateName(state),
            description: descriptions[state],
            color: getLifecycleStateColor(state, info["display.colors"]).color,
          }))}
          onChange={(states) => onChange({ "lifecycle.shown": states })}
        />
      </SetupSetting>
    </>
  );
};
