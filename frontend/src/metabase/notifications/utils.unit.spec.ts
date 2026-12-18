import {
  createMockDashboardNotification,
  createMockNotificationCronSubscription,
  createMockNotificationDashboardHandlerEmail,
  createMockNotificationDashboardPayload,
  createMockNotificationRecipientUser,
  createMockUser,
  createMockUserInfo,
} from "metabase-types/api/mocks";

import { canArchive, formatSubscriptionSchedule, formatTitle } from "./utils";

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

  it("ignores extra spacing in the cron", () => {
    expect(
      formatSubscriptionSchedule(
        createMockNotificationCronSubscription({
          cron_schedule: " 0  0 8 * * ?  * ",
        }),
      ),
    ).toBe("daily at 8:00 AM");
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

describe("canArchive", () => {
  const creator = createMockUser({ id: 1 });

  const getNotification = (
    recipientIds: number[],
    flags: {
      caller_is_recipient: boolean;
      has_other_recipients: boolean;
      can_write?: boolean;
    },
  ) =>
    createMockDashboardNotification({
      creator: createMockUserInfo({ id: creator.id }),
      creator_id: creator.id,
      handlers: [
        createMockNotificationDashboardHandlerEmail({
          recipients: recipientIds.map((user_id) =>
            createMockNotificationRecipientUser({ user_id }),
          ),
        }),
      ],
      can_write: true,
      ...flags,
    });

  it("unsubscribes a creator whose co-recipients are hidden from them", () => {
    const notification = getNotification([creator.id], {
      caller_is_recipient: true,
      has_other_recipients: true,
    });

    expect(canArchive(notification, creator)).toBe(false);
  });

  it("unsubscribes a creator whose recipients the server stripped", () => {
    const notification = getNotification([], {
      caller_is_recipient: true,
      has_other_recipients: true,
    });

    expect(canArchive(notification, creator)).toBe(false);
  });

  it.each([
    { caller_is_recipient: true, has_other_recipients: false },
    { caller_is_recipient: false, has_other_recipients: true },
  ])(
    "archives for a creator when caller_is_recipient=$caller_is_recipient and has_other_recipients=$has_other_recipients",
    (flags) => {
      expect(canArchive(getNotification([], flags), creator)).toBe(true);
    },
  );

  it.each([
    { can_write: false, expected: false },
    { can_write: true, expected: true },
  ])(
    "archives for a creator who is the only recipient only when can_write=$can_write",
    ({ can_write, expected }) => {
      const notification = getNotification([creator.id], {
        caller_is_recipient: true,
        has_other_recipients: false,
        can_write,
      });

      expect(canArchive(notification, creator)).toBe(expected);
    },
  );

  it("never archives for a recipient who is not the creator", () => {
    const notification = getNotification([2], {
      caller_is_recipient: true,
      has_other_recipients: false,
    });

    expect(canArchive(notification, createMockUser({ id: 2 }))).toBe(false);
  });
});
