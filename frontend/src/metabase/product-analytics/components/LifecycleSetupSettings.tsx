import { match } from "ts-pattern";
import { t } from "ttag";

import {
  LIFECYCLE_STATES,
  type LifecycleState,
  type ProductAnalysisGranularity,
} from "metabase-types/api";

import {
  getLifecycleStateColorName,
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
      new: t`Active, and never active before`,
      returning: t`Active, and active the previous day`,
      resurrected: t`Active again, but inactive the previous day`,
      dormant: t`Inactive, but active the previous day`,
    }))
    .with("week", () => ({
      new: t`Active, and never active before`,
      returning: t`Active, and active the previous week`,
      resurrected: t`Active again, but inactive the previous week`,
      dormant: t`Inactive, but active the previous week`,
    }))
    .with("month", () => ({
      new: t`Active, and never active before`,
      returning: t`Active, and active the previous month`,
      resurrected: t`Active again, but inactive the previous month`,
      dormant: t`Inactive, but active the previous month`,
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
            colorName: getLifecycleStateColorName(
              state,
              info["display.colors"],
            ),
          }))}
          onChange={(states) => onChange({ "lifecycle.shown": states })}
        />
      </SetupSetting>
    </>
  );
};
