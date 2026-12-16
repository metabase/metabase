import { t } from "ttag";

import type { SegmentedControlItem } from "metabase/ui";
import type { HabitAnalysisValues } from "metabase-types/api";

import type { SetupSettingsProps } from "../analyses/types";

import { SegmentedControlWidget } from "./SegmentedControlWidget";
import { SetupSetting } from "./SetupSetting";
import { EventDefinitionWidget } from "./event-definition/EventDefinitionWidget";

const getHabitValuesItems = (): SegmentedControlItem<HabitAnalysisValues>[] => [
  { label: t`People`, value: "count" },
  { label: t`Percent of total`, value: "percent" },
];

/** What the setup panel shows for a Habit analysis. */
export const HabitSetupSettings = ({
  info,
  eventQuery,
  onChange,
}: SetupSettingsProps<"habit">) => (
  <>
    <SetupSetting id="habit.active" title={t`What event counts as showing up?`}>
      <EventDefinitionWidget
        id="habit.active"
        value={info["habit.active"]}
        eventQuery={eventQuery}
        emptyLabel={t`Any event`}
        onChange={(event) => onChange({ "habit.active": event })}
      />
    </SetupSetting>
    <SetupSetting id="habit.values" title={t`What value do you want to see?`}>
      <SegmentedControlWidget
        id="habit.values"
        value={info["habit.values"]}
        data={getHabitValuesItems()}
        onChange={(values) => onChange({ "habit.values": values })}
      />
    </SetupSetting>
  </>
);
