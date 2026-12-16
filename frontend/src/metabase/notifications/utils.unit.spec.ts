import {
  createMockDashboardNotification,
  createMockNotificationCronSubscription,
  createMockNotificationDashboardPayload,
} from "metabase-types/api/mocks";

import { formatSubscriptionSchedule, formatTitle } from "./utils";

describe("formatSubscriptionSchedule", () => {
  it.each([
    { cron: "0 0 * * * ? *", expected: "hourly" },
    { cron: "0 0 8 * * ? *", expected: "daily at 8:00 AM" },
    { cron: "0 0 17 ? * 6 *", expected: "Friday at 5:00 PM" },
    {
      cron: "0 0 8 ? * 2#1 *",
      expected: "monthly on the first Monday at 8:00 AM",
    },
    {
      cron: "0 0 8 ? * 6L *",
      expected: "monthly on the last Friday at 8:00 AM",
    },
    {
      cron: "0 0 8 15 * ? *",
      expected: "monthly on the 15th (Midpoint) day at 8:00 AM",
    },
  ])("formats $cron as $expected", ({ cron, expected }) => {
    expect(
      formatSubscriptionSchedule(
        createMockNotificationCronSubscription({ cron_schedule: cron }),
      ),
    ).toBe(expected);
  });

  it("describes a raw cron in words", () => {
    expect(
      formatSubscriptionSchedule(
        createMockNotificationCronSubscription({
          cron_schedule: "0 30 8 * * ? *",
          ui_display_type: "cron/raw",
        }),
      ),
    ).toBe("at 08:30 AM");
  });
});

describe("formatTitle", () => {
  it("names a dashboard subscription after its dashboard", () => {
    const item = createMockDashboardNotification({
      payload: createMockNotificationDashboardPayload({
        dashboard: { id: 1, name: "Sales overview", archived: false },
      }),
    });

    expect(formatTitle({ item, type: "dashboard-notification" })).toBe(
      "Sales overview",
    );
  });

  it("falls back to a generic title without the dashboard", () => {
    const item = createMockDashboardNotification();

    expect(formatTitle({ item, type: "dashboard-notification" })).toBe(
      "Subscription",
    );
  });
});
