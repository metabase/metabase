import type { GetHasOverwriteWarningOpts } from "./utils";
import { getHasOverwriteWarning } from "./utils";

type OverwriteWarningTestCase = GetHasOverwriteWarningOpts & {
  expected: boolean;
};

describe("getHasOverwriteWarning", () => {
  it.each<OverwriteWarningTestCase>([
    {
      type: "read-only",
      savedType: "read-only",
      isEnabled: false,
      hasSyncedContent: true,
      expected: true,
    },
    {
      type: "read-only",
      savedType: "read-write",
      isEnabled: false,
      hasSyncedContent: true,
      expected: true,
    },
    {
      type: "read-only",
      savedType: "read-write",
      isEnabled: true,
      hasSyncedContent: true,
      expected: true,
    },
    {
      type: "read-only",
      savedType: "read-only",
      isEnabled: true,
      hasSyncedContent: true,
      expected: false,
    },
    {
      type: "read-write",
      savedType: "read-only",
      isEnabled: false,
      hasSyncedContent: true,
      expected: false,
    },
    {
      type: "read-write",
      savedType: "read-write",
      isEnabled: true,
      hasSyncedContent: true,
      expected: false,
    },
    {
      type: "read-only",
      savedType: "read-only",
      isEnabled: false,
      hasSyncedContent: false,
      expected: false,
    },
    {
      type: "read-only",
      savedType: "read-write",
      isEnabled: true,
      hasSyncedContent: false,
      expected: false,
    },
    {
      type: "read-only",
      savedType: null,
      isEnabled: false,
      hasSyncedContent: true,
      expected: true,
    },
  ])(
    "returns $expected for selected=$type, saved=$savedType, enabled=$isEnabled, content=$hasSyncedContent",
    ({ expected, ...opts }) => {
      expect(getHasOverwriteWarning(opts)).toBe(expected);
    },
  );
});
