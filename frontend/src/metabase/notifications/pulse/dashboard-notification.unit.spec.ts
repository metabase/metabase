import {
  type Channel,
  DataPermissionValue,
  type DraftDashboardSubscription,
  type NotificationDashboardHandlerEmail,
  type Parameter,
  type SubscriptionSupportingCard,
} from "metabase-types/api";
import {
  createMockChannel,
  createMockDashboardNotification,
  createMockNotificationCronSubscription,
  createMockNotificationDashboardCard,
  createMockNotificationDashboardHandlerEmail,
  createMockNotificationDashboardPayload,
  createMockNotificationHandlerDetails,
  createMockNotificationHandlerSlack,
  createMockNotificationRecipientUser,
  createMockParameter,
  createMockUser,
  createMockUserInfo,
} from "metabase-types/api/mocks";

import {
  getChannelScheduleCron,
  getCreateDashboardNotificationRequest,
  getDashboardNotificationUpdate,
  getDashboardSubscription,
  getUpdateDashboardNotificationRequest,
} from "./dashboard-notification";

const DASHBOARD_ID = 1;

const createSupportingCard = (
  opts?: Partial<SubscriptionSupportingCard>,
): SubscriptionSupportingCard => ({
  id: 1,
  collection_id: null,
  description: null,
  display: "table",
  name: "Orders",
  include_csv: false,
  include_xls: false,
  dashboard_card_id: 1,
  dashboard_id: DASHBOARD_ID,
  parameter_mappings: [],
  download_perms: DataPermissionValue.FULL,
  ...opts,
});

const createDraft = (
  opts?: Partial<DraftDashboardSubscription>,
): DraftDashboardSubscription => ({
  cards: [createSupportingCard()],
  channels: [createMockChannel()],
  parameters: [],
  skip_if_empty: false,
  ...opts,
});

describe("getChannelScheduleCron", () => {
  it.each<[string, Partial<Channel>, string]>([
    ["hourly", { schedule_type: "hourly", schedule_hour: 5 }, "0 0 * * * ? *"],
    ["daily", { schedule_type: "daily", schedule_hour: 8 }, "0 0 8 * * ? *"],
    [
      "daily with the 'Monday, first' defaults of a new channel",
      {
        schedule_type: "daily",
        schedule_hour: 8,
        schedule_day: "mon",
        schedule_frame: "first",
      },
      "0 0 8 * * ? *",
    ],
    [
      "weekly",
      {
        schedule_type: "weekly",
        schedule_hour: 9,
        schedule_day: "tue",
        schedule_frame: "first",
      },
      "0 0 9 ? * 3 *",
    ],
    [
      "monthly on the first day",
      { schedule_type: "monthly", schedule_hour: 7, schedule_frame: "first" },
      "0 0 7 1 * ? *",
    ],
    [
      "monthly on the 15th",
      { schedule_type: "monthly", schedule_hour: 7, schedule_frame: "mid" },
      "0 0 7 15 * ? *",
    ],
    [
      "monthly on the 15th with a weekday",
      {
        schedule_type: "monthly",
        schedule_hour: 7,
        schedule_frame: "mid",
        schedule_day: "wed",
      },
      "0 0 7 15 * ? *",
    ],
    [
      "monthly on the last day",
      { schedule_type: "monthly", schedule_hour: 7, schedule_frame: "last" },
      "0 0 7 L * ? *",
    ],
    [
      "monthly on the first weekday",
      {
        schedule_type: "monthly",
        schedule_hour: 7,
        schedule_frame: "first",
        schedule_day: "mon",
      },
      "0 0 7 ? * 2#1 *",
    ],
    [
      "monthly on the last weekday",
      {
        schedule_type: "monthly",
        schedule_hour: 7,
        schedule_frame: "last",
        schedule_day: "fri",
      },
      "0 0 7 ? * 6L *",
    ],
  ])("formats a %s schedule", (_name, schedule, cron) => {
    expect(getChannelScheduleCron(createMockChannel(schedule))).toBe(cron);
  });

  it("formats a missing schedule as hourly", () => {
    expect(getChannelScheduleCron(undefined)).toBe("0 0 * * * ? *");
  });
});

describe("getDashboardSubscription", () => {
  const user = createMockUser({ id: 1, email: "listed@metabase.test" });

  it.each<[string, Partial<Channel>]>([
    ["0 0 * * * ? *", { schedule_type: "hourly" }],
    ["0 0 8 * * ? *", { schedule_type: "daily", schedule_hour: 8 }],
    [
      "0 0 9 ? * 3 *",
      { schedule_type: "weekly", schedule_hour: 9, schedule_day: "tue" },
    ],
    [
      "0 0 7 15 * ? *",
      { schedule_type: "monthly", schedule_hour: 7, schedule_frame: "mid" },
    ],
    [
      "0 0 7 ? * 6L *",
      {
        schedule_type: "monthly",
        schedule_hour: 7,
        schedule_frame: "last",
        schedule_day: "fri",
      },
    ],
  ])("reads the cron %s as a schedule", (cron, schedule) => {
    const notification = createMockDashboardNotification({
      subscriptions: [
        createMockNotificationCronSubscription({ cron_schedule: cron }),
      ],
    });

    const [channel] = getDashboardSubscription(notification, {
      dashboardName: "Dashboard",
      dashboardCards: [],
      users: [],
    }).channels;

    expect(channel).toMatchObject({
      schedule_hour: null,
      schedule_day: null,
      schedule_frame: null,
      ...schedule,
    });
  });

  it("maps the handlers, recipients, cards and payload", () => {
    const notification = createMockDashboardNotification({
      id: 5,
      active: true,
      creator_id: 3,
      payload: createMockNotificationDashboardPayload({
        dashboard_id: DASHBOARD_ID,
        skip_if_empty: true,
        parameters: [{ id: "p1", name: "P", slug: "p", type: "category" }],
        dashboard_subscription_dashcards: [
          createMockNotificationDashboardCard({
            card_id: 1,
            dashboard_card_id: 1,
            include_csv: true,
            format_rows: false,
          }),
          createMockNotificationDashboardCard({
            card_id: 99,
            dashboard_card_id: 99,
          }),
        ],
      }),
      handlers: [
        createMockNotificationDashboardHandlerEmail({
          id: 12,
          details: createMockNotificationHandlerDetails({
            subject: "Hi",
            include_pdf: true,
          }),
          recipients: [
            createMockNotificationRecipientUser({ id: 20, user_id: 1 }),
            createMockNotificationRecipientUser({
              id: 21,
              user_id: 2,
              user: createMockUserInfo({
                id: 2,
                email: "unlisted@metabase.test",
              }),
            }),
            {
              id: 22,
              type: "notification-recipient/raw-value",
              details: { value: "external@example.com" },
            },
          ],
        }),
        createMockNotificationHandlerSlack({
          id: 13,
          details: createMockNotificationHandlerDetails(),
          recipients: [
            {
              id: 23,
              type: "notification-recipient/raw-value",
              details: { value: "#general", channel_id: "C001" },
            },
          ],
        }),
      ],
    });

    const subscription = getDashboardSubscription(notification, {
      dashboardName: "My dashboard",
      dashboardCards: [
        createSupportingCard({ download_perms: DataPermissionValue.NONE }),
      ],
      users: [user],
    });

    expect(subscription).toMatchObject({
      id: 5,
      name: "My dashboard",
      dashboard_id: DASHBOARD_ID,
      archived: false,
      skip_if_empty: true,
      parameters: [{ id: "p1" }],
    });
    expect(subscription.cards).toEqual([
      createSupportingCard({
        download_perms: DataPermissionValue.NONE,
        include_csv: true,
        include_xls: false,
        format_rows: false,
        pivot_results: false,
      }),
    ]);
    expect(subscription.channels).toMatchObject([
      {
        id: 12,
        channel_type: "email",
        enabled: true,
        details: { subject: "Hi", attachment_only: false, include_pdf: true },
        recipients: [
          user,
          { id: 2, email: "unlisted@metabase.test" },
          { email: "external@example.com" },
        ],
      },
      {
        id: 13,
        channel_type: "slack",
        details: { channel: "#general", channel_id: "C001" },
      },
    ]);
  });
});

describe("getDashboardSubscription with an email handler that shows no recipient", () => {
  const emailHandler = createMockNotificationDashboardHandlerEmail({
    id: 12,
    recipients: [
      createMockNotificationRecipientUser({ id: 21, user_id: 2, user: null }),
    ],
  });
  const slackHandler = createMockNotificationHandlerSlack({ id: 13 });
  const opts = { dashboardName: "Dashboard", dashboardCards: [], users: [] };

  it("leaves it out of the channels when another handler is shown", () => {
    const notification = createMockDashboardNotification({
      handlers: [emailHandler, slackHandler],
    });

    expect(getDashboardSubscription(notification, opts).channels).toEqual([
      expect.objectContaining({ id: 13, channel_type: "slack" }),
    ]);
  });

  it("keeps it as a channel when it is the only handler", () => {
    const notification = createMockDashboardNotification({
      handlers: [emailHandler],
    });

    expect(getDashboardSubscription(notification, opts).channels).toEqual([
      expect.objectContaining({
        id: 12,
        channel_type: "email",
        recipients: [],
      }),
    ]);
  });
});

describe("getCreateDashboardNotificationRequest", () => {
  it("builds a request without ids, with every handler detail", () => {
    const draft = createDraft({
      skip_if_empty: true,
      cards: [createSupportingCard({ include_xls: true, pivot_results: true })],
      channels: [
        createMockChannel({
          id: 12,
          channel_type: "email",
          schedule_type: "daily",
          schedule_hour: 8,
          schedule_day: "mon",
          schedule_frame: "first",
          recipients: [
            createMockUser({ id: 7 }),
            { email: "external@example.com" },
          ],
          details: {},
        }),
        createMockChannel({
          channel_type: "slack",
          details: {
            channel: "#general",
            channel_id: "C001",
            attachment_only: true,
          },
        }),
        createMockChannel({ channel_type: "http", channel_id: 4 }),
      ],
    });

    expect(getCreateDashboardNotificationRequest(draft, DASHBOARD_ID)).toEqual({
      payload_type: "notification/dashboard",
      payload: {
        dashboard_id: DASHBOARD_ID,
        parameters: [],
        skip_if_empty: true,
        dashboard_subscription_dashcards: [
          {
            card_id: 1,
            dashboard_card_id: 1,
            include_csv: false,
            include_xls: true,
            format_rows: undefined,
            pivot_results: true,
          },
        ],
      },
      handlers: [
        {
          channel_type: "channel/email",
          active: true,
          details: {
            subject: null,
            attachment_only: false,
            include_pdf: false,
          },
          recipients: [
            {
              type: "notification-recipient/user",
              user_id: 7,
              details: null,
            },
            {
              type: "notification-recipient/raw-value",
              details: { value: "external@example.com" },
            },
          ],
        },
        {
          channel_type: "channel/slack",
          active: true,
          details: { subject: null, attachment_only: true, include_pdf: false },
          recipients: [
            {
              type: "notification-recipient/raw-value",
              details: { value: "#general", channel_id: "C001" },
            },
          ],
        },
      ],
      subscriptions: [
        {
          type: "notification-subscription/cron",
          event_name: null,
          cron_schedule: "0 0 8 * * ? *",
          ui_display_type: "cron/builder",
        },
      ],
    });
  });
});

describe("getUpdateDashboardNotificationRequest", () => {
  const notification = createMockDashboardNotification({
    id: 5,
    payload: createMockNotificationDashboardPayload({
      dashboard_id: DASHBOARD_ID,
    }),
    subscriptions: [
      createMockNotificationCronSubscription({
        id: 30,
        cron_schedule: "0 0 9 ? * 3 *",
      }),
    ],
    handlers: [
      createMockNotificationDashboardHandlerEmail({
        id: 12,
        details: createMockNotificationHandlerDetails({ subject: "Hi" }),
        recipients: [
          createMockNotificationRecipientUser({ id: 20, user_id: 1 }),
          {
            id: 22,
            type: "notification-recipient/raw-value",
            details: { value: "external@example.com" },
          },
        ],
      }),
    ],
  });
  const opts = {
    dashboardName: "Dashboard",
    dashboardCards: [createSupportingCard()],
    users: [createMockUser({ id: 1 })],
  };

  it("sends back an unchanged notification with its ids", () => {
    const subscription = getDashboardSubscription(notification, opts);

    const request = getUpdateDashboardNotificationRequest(
      subscription,
      notification,
    );

    expect(request).toMatchObject({
      id: 5,
      active: true,
      payload: { dashboard_id: DASHBOARD_ID },
      subscriptions: [{ id: 30, cron_schedule: "0 0 9 ? * 3 *" }],
      handlers: [
        {
          id: 12,
          details: {
            subject: "Hi",
            attachment_only: false,
            include_pdf: false,
          },
          recipients: [
            { id: 20, type: "notification-recipient/user", user_id: 1 },
            {
              id: 22,
              type: "notification-recipient/raw-value",
              details: { value: "external@example.com" },
            },
          ],
        },
      ],
    });
    expect(
      getDashboardSubscription(
        { ...notification, ...request, creator: notification.creator },
        opts,
      ),
    ).toEqual(subscription);
  });

  it("keeps the saved dashboard and gives new recipients no id", () => {
    const subscription = getDashboardSubscription(notification, opts);
    const [channel] = subscription.channels;

    const request = getUpdateDashboardNotificationRequest(
      {
        ...subscription,
        dashboard_id: 999,
        channels: [
          {
            ...channel,
            schedule_type: "daily",
            recipients: [{ email: "new@example.com" }],
          },
        ],
      },
      notification,
    );

    expect(request.payload.dashboard_id).toBe(DASHBOARD_ID);
    expect(request.subscriptions[0].cron_schedule).toBe("0 0 9 * * ? *");
    expect(request.handlers[0].recipients).toEqual([
      {
        type: "notification-recipient/raw-value",
        details: { value: "new@example.com" },
      },
    ]);
  });

  it("keeps the recipients of deactivated users, which the sidebar doesn't show", () => {
    const deactivatedRecipient = createMockNotificationRecipientUser({
      id: 21,
      user_id: 2,
      user: null,
    });
    const withDeactivated = {
      ...notification,
      handlers: [
        createMockNotificationDashboardHandlerEmail({
          id: 12,
          recipients: [
            createMockNotificationRecipientUser({ id: 20, user_id: 1 }),
            deactivatedRecipient,
          ],
        }),
      ],
    };
    const subscription = getDashboardSubscription(withDeactivated, opts);
    const [channel] = subscription.channels;

    expect(channel.recipients).toEqual([opts.users[0]]);

    const request = getUpdateDashboardNotificationRequest(
      { ...subscription, channels: [{ ...channel, recipients: [] }] },
      withDeactivated,
    );

    expect(request.handlers[0].recipients).toEqual([
      {
        id: 21,
        type: "notification-recipient/user",
        user_id: 2,
        details: null,
      },
    ]);
  });

  describe("an email channel that the sidebar dropped", () => {
    const slackHandler = createMockNotificationHandlerSlack({
      id: 13,
      recipients: [
        {
          id: 41,
          type: "notification-recipient/raw-value",
          details: { value: "#general", channel_id: "C001" },
        },
      ],
    });
    const withEmailHandler = (
      recipients: NotificationDashboardHandlerEmail["recipients"],
    ) => ({
      ...notification,
      handlers: [
        createMockNotificationDashboardHandlerEmail({
          id: 12,
          active: false,
          details: createMockNotificationHandlerDetails({ subject: "Hi" }),
          recipients,
        }),
        slackHandler,
      ],
    });
    // the sidebar drops an email channel with no recipients before saving
    const getRequestWithoutEmailChannel = (
      saved: ReturnType<typeof withEmailHandler>,
    ) => {
      const subscription = getDashboardSubscription(saved, opts);
      return getUpdateDashboardNotificationRequest(
        {
          ...subscription,
          channels: subscription.channels.filter(
            (channel) => channel.channel_type !== "email",
          ),
        },
        saved,
      );
    };

    it("sends back a handler whose recipients are all deactivated users", () => {
      const saved = withEmailHandler([
        createMockNotificationRecipientUser({ id: 21, user_id: 2, user: null }),
      ]);

      expect(getRequestWithoutEmailChannel(saved).handlers).toEqual([
        expect.objectContaining({ id: 13, channel_type: "channel/slack" }),
        {
          id: 12,
          channel_type: "channel/email",
          active: false,
          details: createMockNotificationHandlerDetails({ subject: "Hi" }),
          recipients: [
            {
              id: 21,
              type: "notification-recipient/user",
              user_id: 2,
              details: null,
            },
          ],
        },
      ]);
    });

    it("sends back a handler whose recipients the server hid", () => {
      const saved = withEmailHandler([]);

      expect(getRequestWithoutEmailChannel(saved).handlers).toEqual([
        expect.objectContaining({ id: 13, channel_type: "channel/slack" }),
        {
          id: 12,
          channel_type: "channel/email",
          active: false,
          details: createMockNotificationHandlerDetails({ subject: "Hi" }),
          recipients: [],
        },
      ]);
    });

    it("sends back a handler whose shown recipients the editor removed", () => {
      const saved = withEmailHandler([
        createMockNotificationRecipientUser({ id: 20, user_id: 1 }),
        createMockNotificationRecipientUser({ id: 21, user_id: 2, user: null }),
      ]);

      expect(getRequestWithoutEmailChannel(saved).handlers).toEqual([
        expect.objectContaining({ id: 13, channel_type: "channel/slack" }),
        {
          id: 12,
          channel_type: "channel/email",
          active: false,
          details: createMockNotificationHandlerDetails({ subject: "Hi" }),
          recipients: [
            {
              id: 21,
              type: "notification-recipient/user",
              user_id: 2,
              details: null,
            },
          ],
        },
      ]);
    });

    it("gives a new email channel the id of the saved email handler", () => {
      const saved = withEmailHandler([]);
      const subscription = getDashboardSubscription(saved, opts);

      const request = getUpdateDashboardNotificationRequest(
        {
          ...subscription,
          channels: [
            ...subscription.channels,
            createMockChannel({
              channel_type: "email",
              recipients: [{ email: "new@example.com" }],
            }),
          ],
        },
        saved,
      );

      expect(request.handlers).toEqual([
        expect.objectContaining({ id: 13, channel_type: "channel/slack" }),
        expect.objectContaining({
          id: 12,
          channel_type: "channel/email",
          recipients: [
            {
              type: "notification-recipient/raw-value",
              details: { value: "new@example.com" },
            },
          ],
        }),
      ]);
    });
  });
});

describe("getDashboardNotificationUpdate", () => {
  it("sends the whole notification", () => {
    const notification = createMockDashboardNotification();

    expect(getDashboardNotificationUpdate(notification)).toEqual(notification);
  });

  it("rejects a notification without exactly one subscription", () => {
    const notification = createMockDashboardNotification({ subscriptions: [] });

    expect(() => getDashboardNotificationUpdate(notification)).toThrow();
  });
});

describe("filter values", () => {
  const savedParameter = createMockParameter({
    id: "p1",
    name: "Category",
    slug: "category",
    type: "string/=",
    value: ["Gizmo"],
    default: ["Widget"],
  });
  const otherParameter = createMockParameter({
    id: "p2",
    name: "Count",
    slug: "count",
    type: "number/>=",
    value: [10],
  });
  const opts = {
    dashboardName: "Dashboard",
    dashboardCards: [createSupportingCard()],
    users: [],
  };
  const getNotification = (parameters: Parameter[] | null) =>
    createMockDashboardNotification({
      id: 5,
      payload: createMockNotificationDashboardPayload({
        dashboard_id: DASHBOARD_ID,
        parameters,
      }),
    });

  it.each<[string, Parameter[] | null, Parameter[]]>([
    ["saved filter values", [savedParameter], [savedParameter]],
    ["an empty list", [], []],
    ["no list", null, []],
  ])("loads %s", (_name, parameters, expected) => {
    expect(
      getDashboardSubscription(getNotification(parameters), opts).parameters,
    ).toEqual(expected);
  });

  it.each<[string, Parameter[]]>([
    ["filter values", [savedParameter, otherParameter]],
    ["an empty list", []],
  ])("creates a notification with %s", (_name, parameters) => {
    const request = getCreateDashboardNotificationRequest(
      createDraft({ parameters }),
      DASHBOARD_ID,
    );

    expect(request.payload.parameters).toEqual(parameters);
  });

  it.each<[string, Parameter[], Parameter[]]>([
    [
      "a changed filter value",
      [savedParameter],
      [{ ...savedParameter, value: ["Doohickey"] }],
    ],
    ["an added filter value", [], [savedParameter]],
    [
      "a cleared filter value",
      [savedParameter, otherParameter],
      [otherParameter],
    ],
    ["every filter value cleared", [savedParameter], []],
  ])("updates a notification with %s", (_name, saved, edited) => {
    const notification = getNotification(saved);
    const subscription = getDashboardSubscription(notification, opts);

    const request = getUpdateDashboardNotificationRequest(
      { ...subscription, parameters: edited },
      notification,
    );

    expect(request.payload.parameters).toEqual(edited);
    expect(
      getDashboardSubscription(
        { ...notification, ...request, creator: notification.creator },
        opts,
      ).parameters,
    ).toEqual(edited);
  });
});
