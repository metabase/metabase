import { SegmentedControl, type SegmentedControlItem } from "metabase/ui";

import { getSetupSettingLabelId } from "./SetupSetting";

type SegmentedControlWidgetProps<Value extends string> = {
  id: string;
  value: Value;
  onChange: (value: Value) => void;
  data: readonly SegmentedControlItem<Value>[];
};

/** A setting with a few options, named by the setting's title. */
export const SegmentedControlWidget = <Value extends string>({
  id,
  value,
  onChange,
  data,
}: SegmentedControlWidgetProps<Value>) => (
  <SegmentedControl
    aria-labelledby={getSetupSettingLabelId(id)}
    value={value}
    data={data}
    fullWidth
    onChange={onChange}
  />
);
