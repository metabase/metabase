import MetabaseSettings from "metabase/utils/settings";
import {
  type ChannelApiResponse,
  type ChannelSpec,
  DataPermissionValue,
  type NotificationDashboardHandlerEmail,
  type Parameter,
  type ScheduleSettings,
  type SubscriptionSupportingCard,
} from "metabase-types/api";
import {
  createMockDashboardNotification,
  createMockNotificationCronSubscription,
  createMockNotificationDashboardCard,
  createMockNotificationDashboardHandlerEmail,
  createMockNotificationDashboardPayload,
  createMockNotificationHandlerDetails,
  createMockNotificationHandlerHttp,
  createMockNotificationHandlerSlack,
  createMockNotificationRecipientUser,
  createMockParameter,
  createMockUser,
  createMockUserInfo,
} from "metabase-types/api/mocks";

import {
  type DashboardSubscriptionDraft,
  getCronSchedule,
  getDashboardNotificationUpdate,
  getEditableHandler,
  getNewSubscriptionDraft,
  getSaveRequest,
  getScheduleCron,
  getShownHandlers,
  getShownRecipients,
  getSubscriptionCards,
  getSubscriptionDraft,
  getTestSendRequest,
  isSubscriptionDraftValid,
  withPickedRecipients,
  withSavedSlackRecipientIds,
} from "./dashboard-subscription";

const DASHBOARD_ID = 1;

const createChannelSpec = (opts: Partial<ChannelSpec>): ChannelSpec => ({
  type: "email",
  name: "Email",
  schedules: ["hourly", "daily", "weekly", "monthly"],
  schedule_type: "hourly",
  allows_recipients: true,
  configured: true,
  ...opts,
});

const CHANNEL_INFO: ChannelApiResponse = {
  channels: {
    email: { ...createChannelSpec({ type: "email" }), recipients: ["user"] },
    slack: { ...createChannelSpec({ type: "slack" }), fields: [] },
    http: createChannelSpec({ type: "http" }),
  },
};

const CHANNEL_SPECS = CHANNEL_INFO.channels;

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

const DASHBOARD_CARDS = [createSupportingCard()];
const SAVE_OPTS = {
  dashboardCards: DASHBOARD_CARDS,
  channelSpecs: CHANNEL_SPECS,
};

describe("getScheduleCron", () => {
  it.each<[string, ScheduleSettings, string]>([
    ["hourly", { schedule_type: "hourly", schedule_hour: 5 }, "0 0 * * * ? *"],
    ["daily", { schedule_type: "daily", schedule_hour: 8 }, "0 0 8 * * ? *"],
    [
      "daily with the 'Monday, first' defaults of a new subscription",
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
    expect(getScheduleCron(schedule)).toBe(cron);
  });

  it("formats a missing schedule as hourly", () => {
    expect(getScheduleCron(undefined)).toBe("0 0 * * * ? *");
  });
});

describe("getCronSchedule", () => {
  it.each<[string, Partial<ScheduleSettings>]>([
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
    ["0  0 8 * * ?", { schedule_type: "daily", schedule_hour: 8 }],
    ["0 0 8 * * L#1", { schedule_type: "hourly" }],
    ["garbage", { schedule_type: "hourly" }],
  ])("reads the cron %s as a schedule", (cron, schedule) => {
    expect(getCronSchedule(cron)).toEqual({
      schedule_hour: null,
      schedule_day: null,
      schedule_frame: null,
      ...schedule,
    });
  });
});

describe("getShownHandlers with an email handler that shows no recipient", () => {
  const emailHandler = createMockNotificationDashboardHandlerEmail({
    id: 12,
    recipients: [
      createMockNotificationRecipientUser({ id: 21, user_id: 2, user: null }),
    ],
  });
  const slackHandler = createMockNotificationHandlerSlack({ id: 13 });

  it("leaves it out when another handler is shown", () => {
    expect(getShownHandlers([emailHandler, slackHandler])).toEqual([
      slackHandler,
    ]);
  });

  it("keeps it when it is the only handler", () => {
    expect(getShownHandlers([emailHandler])).toEqual([emailHandler]);
  });
});

describe("getEditableHandler", () => {
  const UNCONFIGURED_CHANNEL_INFO: ChannelApiResponse = {
    channels: {
      email: {
        ...createChannelSpec({ type: "email", configured: false }),
        recipients: ["user"],
      },
      slack: {
        ...createChannelSpec({ type: "slack", configured: false }),
        fields: [],
      },
    },
  };

  it("returns the handler when the dashboard can edit it", () => {
    const handler = createMockNotificationHandlerSlack();
    expect(getEditableHandler(handler, CHANNEL_INFO)).toBe(handler);
  });

  it.each([CHANNEL_INFO, UNCONFIGURED_CHANNEL_INFO])(
    "returns an email or Slack handler the form input lists, set up or not",
    (channelInfo) => {
      const email = createMockNotificationDashboardHandlerEmail();
      const slack = createMockNotificationHandlerSlack();
      expect(getEditableHandler(email, channelInfo)).toBe(email);
      expect(getEditableHandler(slack, channelInfo)).toBe(slack);
    },
  );

  it("returns null for a handler the form input leaves out", () => {
    expect(
      getEditableHandler(createMockNotificationDashboardHandlerEmail(), {
        channels: {},
      }),
    ).toBeNull();
  });

  it("returns null for a webhook, even when it is configured", () => {
    expect(
      getEditableHandler(createMockNotificationHandlerHttp(), CHANNEL_INFO),
    ).toBeNull();
  });

  it("returns null for a subscription without a handler", () => {
    expect(getEditableHandler(undefined, CHANNEL_INFO)).toBeNull();
  });
});

describe("recipients", () => {
  const listedUser = createMockUser({ id: 1, email: "listed@metabase.test" });
  const handler = createMockNotificationDashboardHandlerEmail({
    recipients: [
      createMockNotificationRecipientUser({ id: 20, user_id: 1 }),
      createMockNotificationRecipientUser({
        id: 21,
        user_id: 2,
        user: createMockUserInfo({ id: 2, email: "unlisted@metabase.test" }),
      }),
      createMockNotificationRecipientUser({ id: 23, user_id: 3, user: null }),
      {
        id: 22,
        type: "notification-recipient/raw-value",
        details: { value: "external@example.com" },
      },
    ],
  });

  it("shows listed users, hydrated users and addresses, but not deactivated users", () => {
    expect(getShownRecipients(handler, [listedUser])).toEqual([
      { ...listedUser, entityId: 20 },
      expect.objectContaining({
        id: 2,
        email: "unlisted@metabase.test",
        entityId: 21,
      }),
      { email: "external@example.com", entityId: 22 },
    ]);
  });

  it("keeps the ids of picked recipients and the recipients it doesn't show", () => {
    const [user, , raw] = getShownRecipients(handler, [listedUser]);
    const newUser = createMockUser({ id: 4 });

    expect(
      withPickedRecipients(handler, [raw, user, newUser]).recipients,
    ).toEqual([
      {
        id: 22,
        type: "notification-recipient/raw-value",
        details: { value: "external@example.com" },
      },
      expect.objectContaining({
        id: 20,
        type: "notification-recipient/user",
        user_id: 1,
      }),
      expect.objectContaining({
        type: "notification-recipient/user",
        user_id: 4,
        user: newUser,
      }),
      handler.recipients?.[2],
    ]);
  });
});

describe("withSavedSlackRecipientIds", () => {
  const savedHandler = createMockNotificationHandlerSlack({
    id: 13,
    recipients: [
      {
        id: 41,
        type: "notification-recipient/raw-value",
        details: { value: "#general", channel_id: "C001" },
      },
    ],
  });
  const withChannel = (value: string, channel_id: string) =>
    createMockNotificationHandlerSlack({
      id: 13,
      recipients: [
        {
          type: "notification-recipient/raw-value",
          details: { value, channel_id },
        },
      ],
    });

  it("keeps the id of the recipient when the channel is unchanged", () => {
    expect(
      withSavedSlackRecipientIds(withChannel("#general", "C001"), savedHandler)
        .recipients,
    ).toEqual([savedHandler.recipients?.[0]]);
  });

  it("gives no id to a recipient of another channel", () => {
    expect(
      withSavedSlackRecipientIds(withChannel("#random", "C002"), savedHandler)
        .recipients,
    ).toEqual([
      {
        type: "notification-recipient/raw-value",
        details: { value: "#random", channel_id: "C002" },
      },
    ]);
  });

  it("gives no id to the recipient of a new handler", () => {
    const handler = withChannel("#general", "C001");
    expect(withSavedSlackRecipientIds(handler, undefined)).toBe(handler);
  });
});

describe("getSubscriptionCards", () => {
  it("joins the dashboard's cards with the notification's attachment options", () => {
    expect(
      getSubscriptionCards(
        [
          createSupportingCard({ download_perms: DataPermissionValue.NONE }),
          createSupportingCard({ id: 2, dashboard_card_id: 2 }),
        ],
        [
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
      ),
    ).toEqual([
      createSupportingCard({
        download_perms: DataPermissionValue.NONE,
        include_csv: true,
        include_xls: false,
        format_rows: false,
        pivot_results: false,
      }),
      createSupportingCard({ id: 2, dashboard_card_id: 2 }),
    ]);
  });

  const migratedDashcard = createMockNotificationDashboardCard({
    card_id: 1,
    dashboard_card_id: null,
    include_csv: true,
    include_xls: true,
    format_rows: false,
    pivot_results: true,
  });

  it("gives options without a dashboard card to the card's only dashboard card", () => {
    expect(
      getSubscriptionCards([createSupportingCard()], [migratedDashcard]),
    ).toEqual([
      createSupportingCard({
        include_csv: true,
        include_xls: true,
        format_rows: false,
        pivot_results: true,
      }),
    ]);
  });

  it("doesn't give options without a dashboard card to a card on two dashboard cards", () => {
    const cards = [
      createSupportingCard({ dashboard_card_id: 1 }),
      createSupportingCard({ dashboard_card_id: 2 }),
    ];
    expect(getSubscriptionCards(cards, [migratedDashcard])).toEqual(cards);
  });

  it("prefers the options of the card's own dashboard card", () => {
    expect(
      getSubscriptionCards(
        [createSupportingCard()],
        [
          migratedDashcard,
          createMockNotificationDashboardCard({
            card_id: 1,
            dashboard_card_id: 1,
            include_csv: false,
          }),
        ],
      ),
    ).toMatchObject([{ include_csv: false }]);
  });
});

describe("isSubscriptionDraftValid", () => {
  const getDraft = (
    schedule: ScheduleSettings,
    recipients: NotificationDashboardHandlerEmail["recipients"],
  ): DashboardSubscriptionDraft => ({
    notification: createMockDashboardNotification({
      handlers: [createMockNotificationDashboardHandlerEmail({ recipients })],
    }),
    schedule,
  });
  const recipient = createMockNotificationRecipientUser();

  it("needs a schedule with every field its type needs", () => {
    expect(
      isSubscriptionDraftValid(
        getDraft({ schedule_type: "daily", schedule_hour: 8 }, [recipient]),
        CHANNEL_SPECS,
      ),
    ).toBe(true);
    expect(
      isSubscriptionDraftValid(
        getDraft({ schedule_type: "daily", schedule_hour: null }, [recipient]),
        CHANNEL_SPECS,
      ),
    ).toBe(false);
  });

  it("needs a recipient the sidebar shows", () => {
    expect(
      isSubscriptionDraftValid(
        getDraft({ schedule_type: "hourly" }, [{ ...recipient, user: null }]),
        CHANNEL_SPECS,
      ),
    ).toBe(false);
  });
});

describe("getSaveRequest", () => {
  it("builds a create request without ids, with every handler detail", () => {
    const draft = getNewSubscriptionDraft(
      DASHBOARD_ID,
      createChannelSpec({ type: "email" }),
    );
    const request = getSaveRequest(
      {
        notification: {
          ...draft.notification,
          payload: {
            ...draft.notification.payload,
            skip_if_empty: true,
            dashboard_subscription_dashcards: [
              createMockNotificationDashboardCard({
                include_xls: true,
                format_rows: null,
                pivot_results: true,
              }),
            ],
          },
          handlers: [
            withPickedRecipients(
              createMockNotificationDashboardHandlerEmail({
                id: undefined,
                details: null,
                recipients: [],
              }),
              [createMockUser({ id: 7 }), { email: "external@example.com" }],
            ),
            createMockNotificationHandlerSlack({
              id: undefined,
              details: createMockNotificationHandlerDetails({
                attachment_only: true,
              }),
              recipients: [
                {
                  type: "notification-recipient/raw-value",
                  details: { value: "#general", channel_id: "C001" },
                },
              ],
            }),
          ],
        },
        schedule: {
          ...draft.schedule,
          schedule_type: "daily",
          schedule_hour: 8,
        },
      },
      SAVE_OPTS,
    );

    expect(request).toEqual({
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
            { type: "notification-recipient/user", user_id: 7, details: null },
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

  it("leaves out a new handler it can't send to", () => {
    const draft = getNewSubscriptionDraft(
      DASHBOARD_ID,
      createChannelSpec({ type: "slack" }),
    );
    expect(getSaveRequest(draft, SAVE_OPTS).handlers).toEqual([]);
  });

  it("sends back unchanged a saved Slack handler the caller can't edit", () => {
    const slackHandler = createMockNotificationHandlerSlack({
      id: 13,
      details: createMockNotificationHandlerDetails({ include_pdf: true }),
      recipients: [
        {
          id: 41,
          type: "notification-recipient/raw-value",
          details: { value: "#general", channel_id: "C001" },
        },
      ],
    });
    const draft = getSubscriptionDraft(
      createMockDashboardNotification({
        id: 5,
        handlers: [
          createMockNotificationDashboardHandlerEmail({
            id: 12,
            recipients: [
              createMockNotificationRecipientUser({ id: 20, user_id: 7 }),
            ],
          }),
          slackHandler,
        ],
      }),
    );
    expect(
      getSaveRequest(draft, {
        ...SAVE_OPTS,
        channelSpecs: { email: CHANNEL_SPECS.email },
      }).handlers,
    ).toEqual([
      expect.objectContaining({ id: 12, channel_type: "channel/email" }),
      {
        id: 13,
        channel_type: "channel/slack",
        active: true,
        details: {
          subject: null,
          attachment_only: false,
          include_pdf: true,
        },
        recipients: [
          {
            id: 41,
            type: "notification-recipient/raw-value",
            details: { value: "#general", channel_id: "C001" },
          },
        ],
      },
    ]);
  });

  it.each(["0  0 8 * * ?", "garbage"])(
    "keeps the saved cron %s when the schedule isn't edited",
    (cron) => {
      const draft = getSubscriptionDraft(
        createMockDashboardNotification({
          id: 5,
          subscriptions: [
            createMockNotificationCronSubscription({ cron_schedule: cron }),
          ],
        }),
      );
      expect(getSaveRequest(draft, SAVE_OPTS).subscriptions).toMatchObject([
        { cron_schedule: cron },
      ]);
    },
  );

  describe("of a saved notification", () => {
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

    it("sends back an unchanged notification with its ids", () => {
      const request = getSaveRequest(
        getSubscriptionDraft(notification),
        SAVE_OPTS,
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
    });

    it("keeps the saved schedule id and gives new recipients no id", () => {
      const draft = getSubscriptionDraft(notification);
      const [handler] = draft.notification.handlers;
      if (handler.channel_type !== "channel/email") {
        throw new Error("expected an email handler");
      }

      const request = getSaveRequest(
        {
          notification: {
            ...draft.notification,
            handlers: [
              withPickedRecipients({ ...handler, recipients: [] }, [
                { email: "new@example.com" },
              ]),
            ],
          },
          schedule: { ...draft.schedule, schedule_type: "daily" },
        },
        SAVE_OPTS,
      );

      expect(request.payload.dashboard_id).toBe(DASHBOARD_ID);
      expect(request.subscriptions).toMatchObject([
        { id: 30, cron_schedule: "0 0 9 * * ? *" },
      ]);
      expect(request.handlers[0].recipients).toEqual([
        {
          type: "notification-recipient/raw-value",
          details: { value: "new@example.com" },
        },
      ]);
    });

    it("keeps the recipients of deactivated users, which the sidebar doesn't show", () => {
      const handler = createMockNotificationDashboardHandlerEmail({
        id: 12,
        recipients: [
          createMockNotificationRecipientUser({ id: 20, user_id: 1 }),
          createMockNotificationRecipientUser({
            id: 21,
            user_id: 2,
            user: null,
          }),
        ],
      });
      const draft = getSubscriptionDraft({
        ...notification,
        handlers: [handler],
      });
      const [shown] = getShownRecipients(handler, []);

      const request = getSaveRequest(
        {
          ...draft,
          notification: {
            ...draft.notification,
            handlers: [
              withPickedRecipients(handler, [
                shown,
                { email: "new@example.com" },
              ]),
            ],
          },
        },
        SAVE_OPTS,
      );

      expect(request.handlers[0].recipients).toEqual([
        {
          id: 20,
          type: "notification-recipient/user",
          user_id: 1,
          details: null,
        },
        {
          type: "notification-recipient/raw-value",
          details: { value: "new@example.com" },
        },
        {
          id: 21,
          type: "notification-recipient/user",
          user_id: 2,
          details: null,
        },
      ]);
    });
  });

  describe("a saved email handler the sidebar can't send to", () => {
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
    const getRequest = (
      recipients: NotificationDashboardHandlerEmail["recipients"],
    ) => {
      const emailHandler = createMockNotificationDashboardHandlerEmail({
        id: 12,
        active: false,
        details: createMockNotificationHandlerDetails({ subject: "Hi" }),
        recipients,
      });
      const draft = getSubscriptionDraft(
        createMockDashboardNotification({
          id: 5,
          handlers: [emailHandler, slackHandler],
        }),
      );
      // the editor removes every recipient the sidebar shows
      return getSaveRequest(
        {
          ...draft,
          notification: {
            ...draft.notification,
            handlers: [withPickedRecipients(emailHandler, []), slackHandler],
          },
        },
        SAVE_OPTS,
      );
    };
    const keptEmailHandler = {
      id: 12,
      channel_type: "channel/email",
      active: false,
      details: createMockNotificationHandlerDetails({ subject: "Hi" }),
    };

    it("sends back a handler whose recipients are all deactivated users", () => {
      expect(
        getRequest([
          createMockNotificationRecipientUser({
            id: 21,
            user_id: 2,
            user: null,
          }),
        ]).handlers,
      ).toEqual([
        expect.objectContaining({ id: 13, channel_type: "channel/slack" }),
        {
          ...keptEmailHandler,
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
      expect(getRequest([]).handlers).toEqual([
        expect.objectContaining({ id: 13, channel_type: "channel/slack" }),
        { ...keptEmailHandler, recipients: [] },
      ]);
    });

    it("sends back a handler whose shown recipients the editor removed", () => {
      expect(
        getRequest([
          createMockNotificationRecipientUser({ id: 20, user_id: 1 }),
          createMockNotificationRecipientUser({
            id: 21,
            user_id: 2,
            user: null,
          }),
        ]).handlers,
      ).toEqual([
        expect.objectContaining({ id: 13, channel_type: "channel/slack" }),
        {
          ...keptEmailHandler,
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

    it("sends back, without its address, a handler that shows only an address outside the allowed domains", () => {
      MetabaseSettings.set("subscription-allowed-domains", "metabase.test");
      const emailHandler = createMockNotificationDashboardHandlerEmail({
        id: 12,
        active: false,
        details: createMockNotificationHandlerDetails({ subject: "Hi" }),
        recipients: [
          {
            id: 22,
            type: "notification-recipient/raw-value",
            details: { value: "external@example.com" },
          },
        ],
      });
      const draft = getSubscriptionDraft(
        createMockDashboardNotification({
          id: 5,
          handlers: [emailHandler, slackHandler],
        }),
      );

      try {
        expect(getSaveRequest(draft, SAVE_OPTS).handlers).toEqual([
          expect.objectContaining({ id: 13, channel_type: "channel/slack" }),
          { ...keptEmailHandler, recipients: [] },
        ]);
      } finally {
        MetabaseSettings.set("subscription-allowed-domains", null);
      }
    });

    it("sends back a handler with an address outside the allowed domains with its other recipients", () => {
      MetabaseSettings.set("subscription-allowed-domains", "metabase.test");
      const emailHandler = createMockNotificationDashboardHandlerEmail({
        id: 12,
        active: false,
        details: createMockNotificationHandlerDetails({ subject: "Hi" }),
        recipients: [
          createMockNotificationRecipientUser({ id: 20, user_id: 7 }),
          {
            id: 22,
            type: "notification-recipient/raw-value",
            details: { value: "ok@metabase.test" },
          },
          {
            id: 23,
            type: "notification-recipient/raw-value",
            details: { value: "bad@example.com" },
          },
          createMockNotificationRecipientUser({
            id: 21,
            user_id: 2,
            user: null,
          }),
        ],
      });
      const draft = getSubscriptionDraft(
        createMockDashboardNotification({
          id: 5,
          handlers: [emailHandler, slackHandler],
        }),
      );

      try {
        expect(getSaveRequest(draft, SAVE_OPTS).handlers).toEqual([
          expect.objectContaining({ id: 13, channel_type: "channel/slack" }),
          {
            ...keptEmailHandler,
            recipients: [
              {
                id: 20,
                type: "notification-recipient/user",
                user_id: 7,
                details: null,
              },
              {
                id: 22,
                type: "notification-recipient/raw-value",
                details: { value: "ok@metabase.test" },
              },
              {
                id: 21,
                type: "notification-recipient/user",
                user_id: 2,
                details: null,
              },
            ],
          },
        ]);
      } finally {
        MetabaseSettings.set("subscription-allowed-domains", null);
      }
    });
  });
});

describe("getTestSendRequest", () => {
  it("sends to one handler, without ids and without the recipients the sidebar doesn't show", () => {
    const emailHandler = createMockNotificationDashboardHandlerEmail({
      id: 12,
      recipients: [
        createMockNotificationRecipientUser({ id: 20, user_id: 1 }),
        createMockNotificationRecipientUser({ id: 21, user_id: 2, user: null }),
      ],
    });
    const draft = getSubscriptionDraft(
      createMockDashboardNotification({
        id: 5,
        handlers: [emailHandler, createMockNotificationHandlerSlack()],
        subscriptions: [createMockNotificationCronSubscription({ id: 30 })],
      }),
    );

    const request = getTestSendRequest(
      { ...draft, schedule: { schedule_type: "weekly" } },
      emailHandler,
      DASHBOARD_CARDS,
    );

    expect(request).not.toHaveProperty("id");
    expect(request.subscriptions).toEqual([
      {
        type: "notification-subscription/cron",
        event_name: null,
        cron_schedule: "0 0 8 ? * 2 *",
        ui_display_type: "cron/builder",
      },
    ]);
    expect(request.handlers).toEqual([
      {
        channel_type: "channel/email",
        active: true,
        details: createMockNotificationHandlerDetails(),
        recipients: [
          { type: "notification-recipient/user", user_id: 1, details: null },
        ],
      },
    ]);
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
  const getNotification = (parameters: Parameter[] | null) =>
    createMockDashboardNotification({
      id: 5,
      payload: createMockNotificationDashboardPayload({
        dashboard_id: DASHBOARD_ID,
        parameters,
      }),
    });
  const withParameters = (
    draft: DashboardSubscriptionDraft,
    parameters: Parameter[],
  ): DashboardSubscriptionDraft => ({
    ...draft,
    notification: {
      ...draft.notification,
      payload: { ...draft.notification.payload, parameters },
    },
  });

  it.each<[string, Parameter[] | null, Parameter[]]>([
    ["saved filter values", [savedParameter], [savedParameter]],
    ["an empty list", [], []],
    ["no list", null, []],
  ])("loads and sends back %s", (_name, parameters, expected) => {
    expect(
      getSaveRequest(
        getSubscriptionDraft(getNotification(parameters)),
        SAVE_OPTS,
      ).payload.parameters,
    ).toEqual(expected);
  });

  it.each<[string, Parameter[]]>([
    ["filter values", [savedParameter, otherParameter]],
    ["an empty list", []],
  ])("creates a notification with %s", (_name, parameters) => {
    const draft = getNewSubscriptionDraft(
      DASHBOARD_ID,
      createChannelSpec({ type: "email" }),
    );

    expect(
      getSaveRequest(withParameters(draft, parameters), SAVE_OPTS).payload
        .parameters,
    ).toEqual(parameters);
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
    const draft = getSubscriptionDraft(getNotification(saved));

    expect(
      getSaveRequest(withParameters(draft, edited), SAVE_OPTS).payload
        .parameters,
    ).toEqual(edited);
  });

  it("drops the options of a filter value", () => {
    const draft = getSubscriptionDraft(getNotification([]));

    expect(
      getSaveRequest(
        withParameters(draft, [
          { ...savedParameter, options: { "case-sensitive": false } },
        ]),
        SAVE_OPTS,
      ).payload.parameters,
    ).toEqual([savedParameter]);
  });
});
