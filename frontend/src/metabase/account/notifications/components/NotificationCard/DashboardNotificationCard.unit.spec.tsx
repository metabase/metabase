import userEvent from "@testing-library/user-event";
import _ from "underscore";

import { renderWithProviders, screen } from "__support__/ui";
import type { DashboardNotificationListItem } from "metabase/notifications/types";
import type {
  DashboardNotificationHandler,
  NotificationCronSubscription,
  User,
} from "metabase-types/api";
import {
  createMockDashboardNotification,
  createMockNotificationCronSubscription,
  createMockNotificationDashboardHandlerEmail,
  createMockNotificationDashboardPayload,
  createMockNotificationHandlerSlack,
  createMockNotificationRecipientUser,
  createMockUser,
  createMockUserInfo,
} from "metabase-types/api/mocks";

import { DashboardNotificationCard } from "./DashboardNotificationCard";

const CREATOR = createMockUser({ id: 1, common_name: "John Doe" });
const OTHER_USER = createMockUser({ id: 2, common_name: "Jane Roe" });

const DAILY_AT_8 = createMockNotificationCronSubscription({
  cron_schedule: "0 0 8 * * ? *",
});

const getEmailHandler = (userIds: number[] = []) =>
  createMockNotificationDashboardHandlerEmail({
    recipients: userIds.map((user_id) =>
      createMockNotificationRecipientUser({ user_id }),
    ),
  });

const getSlackHandler = (channels: string[]) =>
  createMockNotificationHandlerSlack({
    recipients: channels.map((value) => ({
      type: "notification-recipient/raw-value",
      details: { value },
    })),
  });

type ListItemOpts = {
  dashboardName?: string;
  handlers?: DashboardNotificationHandler[];
  subscription?: NotificationCronSubscription;
};

const getListItem = ({
  dashboardName = "Sales overview",
  handlers = [getEmailHandler()],
  subscription = DAILY_AT_8,
}: ListItemOpts = {}): DashboardNotificationListItem => ({
  item: createMockDashboardNotification({
    payload: createMockNotificationDashboardPayload({
      dashboard_id: 42,
      dashboard: { id: 42, name: dashboardName, archived: false },
    }),
    creator: createMockUserInfo({ id: CREATOR.id, common_name: "John Doe" }),
    creator_id: CREATOR.id,
    handlers,
    subscriptions: [subscription],
    created_at: "2021-05-08T02:02:07.441Z",
  }),
  type: "dashboard-notification",
});

type SetupOpts = {
  listItem?: DashboardNotificationListItem;
  user?: User;
  isEditable?: boolean;
};

const setup = ({
  listItem = getListItem(),
  user = CREATOR,
  isEditable = true,
}: SetupOpts = {}) => {
  const onUnsubscribe = jest.fn<void, [DashboardNotificationListItem]>();
  const onArchive = jest.fn<void, [DashboardNotificationListItem]>();

  renderWithProviders(
    <DashboardNotificationCard
      listItem={listItem}
      user={user}
      isEditable={isEditable}
      onUnsubscribe={onUnsubscribe}
      onArchive={onArchive}
    />,
  );

  return { listItem, onUnsubscribe, onArchive };
};

describe("DashboardNotificationCard", () => {
  it("shows the dashboard name linking to the dashboard, the schedule and the creator", () => {
    setup();

    expect(
      screen.getByRole("link", { name: "Sales overview" }),
    ).toHaveAttribute("href", "/dashboard/42");
    expect(screen.getByText("Emailed daily at 8:00 AM")).toBeInTheDocument();
    expect(
      screen.getByText("Created by you on May 8, 2021"),
    ).toBeInTheDocument();
  });

  it("falls back to a generic title without a dashboard name", () => {
    setup({ listItem: getListItem({ dashboardName: "" }) });

    expect(
      screen.getByRole("link", { name: "Subscription" }),
    ).toBeInTheDocument();
  });

  it("shows one line per channel, with the Slack channels", () => {
    setup({
      listItem: getListItem({
        handlers: [getEmailHandler(), getSlackHandler(["#sales", "#ops"])],
      }),
    });

    expect(screen.getByText("Emailed daily at 8:00 AM")).toBeInTheDocument();
    expect(
      screen.getByText("Slack’d daily at 8:00 AM to #sales, #ops"),
    ).toBeInTheDocument();
  });

  it("shows a Slack channel whose recipients the server stripped", () => {
    setup({
      listItem: getListItem({
        handlers: [_.omit(createMockNotificationHandlerSlack(), "recipients")],
      }),
    });

    expect(screen.getByText("Slack’d daily at 8:00 AM")).toBeInTheDocument();
  });

  it.each([
    ["0 0 * * * ? *", "Emailed hourly"],
    ["0 0 8 ? * 2 *", "Emailed Monday at 8:00 AM"],
    ["0 0 8 ? * 2#1 *", "Emailed monthly on the first Monday at 8:00 AM"],
    ["0 0 8 L * ? *", "Emailed monthly on the last day at 8:00 AM"],
  ])("formats the schedule %s", (cron_schedule, message) => {
    setup({
      listItem: getListItem({
        subscription: createMockNotificationCronSubscription({ cron_schedule }),
      }),
    });

    expect(screen.getByText(message)).toBeInTheDocument();
  });

  it("names another creator", () => {
    setup({ user: OTHER_USER });

    expect(
      screen.getByText("Created by John Doe on May 8, 2021"),
    ).toBeInTheDocument();
  });

  it("unsubscribes a recipient who is not the creator", async () => {
    const { listItem, onUnsubscribe, onArchive } = setup({
      listItem: getListItem({ handlers: [getEmailHandler([OTHER_USER.id])] }),
      user: OTHER_USER,
    });

    await userEvent.click(screen.getByLabelText("close icon"));

    expect(onUnsubscribe).toHaveBeenCalledWith(listItem);
    expect(onArchive).not.toHaveBeenCalled();
  });

  it("unsubscribes the creator when others receive it too", async () => {
    const { listItem, onUnsubscribe, onArchive } = setup({
      listItem: getListItem({
        handlers: [getEmailHandler([CREATOR.id, OTHER_USER.id])],
      }),
    });

    await userEvent.click(screen.getByLabelText("close icon"));

    expect(onUnsubscribe).toHaveBeenCalledWith(listItem);
    expect(onArchive).not.toHaveBeenCalled();
  });

  it("archives when the creator is not a recipient", async () => {
    const { listItem, onUnsubscribe, onArchive } = setup({
      listItem: getListItem({ handlers: [getEmailHandler([OTHER_USER.id])] }),
    });

    await userEvent.click(screen.getByLabelText("close icon"));

    expect(onArchive).toHaveBeenCalledWith(listItem);
    expect(onUnsubscribe).not.toHaveBeenCalled();
  });

  it("archives when the creator is the only recipient", async () => {
    const { listItem, onUnsubscribe, onArchive } = setup({
      listItem: getListItem({ handlers: [getEmailHandler([CREATOR.id])] }),
    });

    await userEvent.click(screen.getByLabelText("close icon"));

    expect(onArchive).toHaveBeenCalledWith(listItem);
    expect(onUnsubscribe).not.toHaveBeenCalled();
  });

  it("unsubscribes the creator when others hidden from them receive it too", async () => {
    const listItem = getListItem({ handlers: [getEmailHandler([CREATOR.id])] });
    const { onUnsubscribe, onArchive } = setup({
      listItem: {
        ...listItem,
        item: {
          ...listItem.item,
          caller_is_recipient: true,
          has_other_recipients: true,
        },
      },
    });

    const action = screen.getByLabelText("close icon");
    await userEvent.hover(action);
    expect(await screen.findByText("Unsubscribe")).toBeInTheDocument();
    expect(screen.queryByText("Delete")).not.toBeInTheDocument();

    await userEvent.click(action);
    expect(onUnsubscribe).toHaveBeenCalledTimes(1);
    expect(onArchive).not.toHaveBeenCalled();
  });

  const getUnwritableListItem = (caller_is_recipient: boolean) => {
    const listItem = getListItem({ handlers: [getSlackHandler(["#sales"])] });
    return {
      ...listItem,
      item: {
        ...listItem.item,
        can_write: false,
        caller_is_recipient,
        has_other_recipients: true,
      },
    };
  };

  it("offers no action to a creator who cannot write and is not a recipient", () => {
    setup({ listItem: getUnwritableListItem(false) });

    expect(screen.queryByLabelText("close icon")).not.toBeInTheDocument();
  });

  it("offers unsubscribe to a creator who cannot write and is a recipient", async () => {
    const { onUnsubscribe, onArchive } = setup({
      listItem: getUnwritableListItem(true),
    });

    const action = screen.getByLabelText("close icon");
    await userEvent.hover(action);
    expect(await screen.findByText("Unsubscribe")).toBeInTheDocument();

    await userEvent.click(action);
    expect(onUnsubscribe).toHaveBeenCalledTimes(1);
    expect(onArchive).not.toHaveBeenCalled();
  });

  it("offers no action when not editable", () => {
    setup({ isEditable: false });

    expect(screen.queryByLabelText("close icon")).not.toBeInTheDocument();
  });
});
