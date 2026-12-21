import type { DatabaseData } from "metabase-types/api";

import { TEST_ENGINES } from "../components/DatabaseForm/tests/setup";

import { getSubmitValues, getValidationSchema } from "./schema";
import { SCAN_ONLY_USED_FIELD_VALUES_SETTING } from "./settings";

const engine = TEST_ENGINES.h2;

const getSubmittedSettings = (settings: unknown) => {
  const schema = getValidationSchema(engine, "h2", true);
  const values: DatabaseData = schema.cast(
    { id: 1, name: "db", engine: "h2", details: { db: "file:x" }, settings },
    { stripUnknown: true },
  );

  return getSubmitValues(engine, values, true).settings;
};

describe("getSubmitValues settings", () => {
  it("submits a boolean value of the scan-only-used setting", () => {
    expect(
      getSubmittedSettings({ [SCAN_ONLY_USED_FIELD_VALUES_SETTING]: true }),
    ).toEqual({ [SCAN_ONLY_USED_FIELD_VALUES_SETTING]: true });
  });

  it("does not submit a null value of the scan-only-used setting", () => {
    expect(
      getSubmittedSettings({ [SCAN_ONLY_USED_FIELD_VALUES_SETTING]: null }),
    ).toBeUndefined();
  });

  it("does not submit a string value of the scan-only-used setting", () => {
    expect(
      getSubmittedSettings({ [SCAN_ONLY_USED_FIELD_VALUES_SETTING]: "true" }),
    ).toBeUndefined();
  });
});
