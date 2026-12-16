import { dayjs } from "metabase/dayjs";

import { shouldShowTrialBanner } from "./utils";

describe("shouldShowTrialBanner", () => {
  const dismissedAt = dayjs("2026-07-29T00:10:00").toISOString();

  afterEach(() => {
    jest.useRealTimers();
  });

  it("should return false when banner was dismissed earlier on same local day (#79322)", () => {
    jest.useFakeTimers();
    jest.setSystemTime(new Date("2026-07-29T23:50:00"));

    expect(
      shouldShowTrialBanner({
        isWithinIframe: false,
        daysRemaining: 2,
        lastDismissed: dismissedAt,
      }),
    ).toBe(false);
  });

  it("should return true when banner was dismissed on previous local day (#79322)", () => {
    jest.useFakeTimers();
    jest.setSystemTime(new Date("2026-07-30T00:10:00"));

    expect(
      shouldShowTrialBanner({
        isWithinIframe: false,
        daysRemaining: 2,
        lastDismissed: dismissedAt,
      }),
    ).toBe(true);
  });
});
