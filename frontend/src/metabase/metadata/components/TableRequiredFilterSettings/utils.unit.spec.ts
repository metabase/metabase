import type { RelativeDatePickerValue } from "metabase/querying/common/types";
import type { TableRequiredFilterDefault } from "metabase-types/api";

import { getPickerValue, getStoredDefault } from "./utils";

describe("getPickerValue and getStoredDefault", () => {
  it.each<TableRequiredFilterDefault>([
    { type: "relative-date", value: -30, unit: "day" },
    { type: "relative-date", value: -3, unit: "month", include_current: true },
    {
      type: "relative-date",
      value: -2,
      unit: "week",
      offset_value: -1,
      offset_unit: "year",
    },
  ])("keeps the stored default %j through the picker", (storedDefault) => {
    const pickerValue = getPickerValue(storedDefault);

    expect(pickerValue).toBeDefined();
    expect(pickerValue && getStoredDefault(pickerValue)).toEqual(storedDefault);
  });

  it("leaves include_current out of a default with an offset", () => {
    const pickerValue: RelativeDatePickerValue = {
      type: "relative",
      value: -30,
      unit: "day",
      offsetValue: -7,
      offsetUnit: "day",
      options: { includeCurrent: true },
    };

    expect(getStoredDefault(pickerValue)).toEqual({
      type: "relative-date",
      value: -30,
      unit: "day",
      offset_value: -7,
      offset_unit: "day",
    });
  });
});
