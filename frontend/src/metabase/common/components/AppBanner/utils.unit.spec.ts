import { dayjs } from "metabase/dayjs";

import { getCurrentUTCTimestamp, shouldShowTrialBanner } from "./utils";

describe("app banner utils", () => {
  describe("shouldShowBanner", () => {
    it("should return false if daysRemaining is less than 0", () => {
      expect(
        shouldShowTrialBanner({
          isWithinIframe: false,
          daysRemaining: -1,
        }),
      ).toBe(false);
    });

    it.each([7, 3, 2, 1, 0])(
      "should return true if daysRemaining is %s but the banner was never dismissed",
      (daysRemaining) => {
        expect(
          shouldShowTrialBanner({
            isWithinIframe: false,
            daysRemaining,
          }),
        ).toBe(true);
      },
    );

    describe("in the last 3 days", () => {
      const now = "2026-07-29T20:00:00.000Z";

      beforeEach(() => {
        jest.useFakeTimers();
        jest.setSystemTime(new Date(now));
      });

      afterEach(() => {
        jest.useRealTimers();
      });

      it.each([3, 2, 1, 0])(
        "should return true if daysRemaining is %s but banner was dismissed before today",
        (daysRemaining) => {
          expect(
            shouldShowTrialBanner({
              isWithinIframe: false,
              daysRemaining,
              lastDismissed: "2026-07-28T23:59:00.000Z",
            }),
          ).toBe(true);
        },
      );

      it.each([3, 2, 1, 0])(
        "should return false if daysRemaining is %s and banner was dismissed today",
        (daysRemaining) => {
          expect(
            shouldShowTrialBanner({
              isWithinIframe: false,
              daysRemaining,
              lastDismissed: "2026-07-29T00:00:00.000Z",
            }),
          ).toBe(false);
        },
      );

      it("should return false when banner was dismissed today and remaining time is not whole number of days", () => {
        const daysRemaining = dayjs("2026-08-01T08:00:00.000Z").diff(
          now,
          "days",
        );

        expect(
          shouldShowTrialBanner({
            isWithinIframe: false,
            daysRemaining,
            lastDismissed: now,
          }),
        ).toBe(false);
      });
    });

    it.each([7, 6, 4])(
      "should return false if daysRemaining is %s and the banner was dismissed at any point in the past",
      (daysRemaining) => {
        expect(
          shouldShowTrialBanner({
            isWithinIframe: false,
            daysRemaining,
            lastDismissed: "2021-11-15",
          }),
        ).toBe(false);
      },
    );

    it.each([7, 6, 4])(
      "should return true if daysRemaining is %s but the banner was never dismissed",
      (daysRemaining) => {
        expect(
          shouldShowTrialBanner({
            isWithinIframe: false,
            daysRemaining,
            lastDismissed: null,
          }),
        ).toBe(true);
      },
    );

    it.each([7, 6, 4])(
      "should return true if daysRemaining is %s but the banner dismissal information is not available",
      (daysRemaining) => {
        expect(
          shouldShowTrialBanner({
            isWithinIframe: false,
            daysRemaining,
            lastDismissed: undefined,
          }),
        ).toBe(true);
      },
    );

    it.each([8, 14, 42, 180])(
      "should return false if daysRemaining is %s (more than 7 days left)",
      (daysRemaining) => {
        expect(
          shouldShowTrialBanner({
            isWithinIframe: false,
            daysRemaining,
            lastDismissed: null,
          }),
        ).toBe(false);
      },
    );

    it("should return false if isWithinIframe is true", () => {
      expect(
        shouldShowTrialBanner({
          isWithinIframe: true,
          daysRemaining: 1,
          lastDismissed: null,
        }),
      ).toBe(false);
    });
  });

  describe("getCurrentUTCTimestamp", () => {
    beforeEach(() => {
      jest.useFakeTimers();
    });

    afterEach(() => {
      jest.useRealTimers();
    });

    it("should return the UTC timestamp from the UTC input", () => {
      jest.setSystemTime(new Date("2024-12-31T23:00:00.000Z"));
      expect(getCurrentUTCTimestamp()).toBe("2024-12-31T23:00:00.000Z");
    });

    it("should return return the UTC timestamp from any given timezone", () => {
      jest.setSystemTime(new Date("2024-12-15T00:00:00.000+07:00"));
      expect(getCurrentUTCTimestamp()).toBe("2024-12-14T17:00:00.000Z");
    });
  });
});
