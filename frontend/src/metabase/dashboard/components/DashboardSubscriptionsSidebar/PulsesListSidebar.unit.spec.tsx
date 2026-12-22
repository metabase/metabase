import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import type {
  ChannelApiResponse,
  DashboardNotificationHandler,
} from "metabase-types/api";
import {
  createMockDashboardNotification,
  createMockNotificationCronSubscription,
  createMockNotificationDashboardHandlerEmail,
  createMockNotificationHandlerDetails,
  createMockNotificationHandlerSlack,
  createMockNotificationRecipientUser,
  createMockUserInfo,
} from "metabase-types/api/mocks";

import { PulsesListSidebar } from "./PulsesListSidebar";

const UNCONFIGURED_EMAIL: ChannelApiResponse = {
  channels: {
    email: {
      type: "email",
      name: "Email",
      schedules: ["hourly", "daily", "weekly", "monthly"],
      schedule_type: "hourly",
      allows_recipients: true,
      configured: false,
      recipients: ["user", "email"],
    },
  },
};

type SetupOpts = {
  handler: DashboardNotificationHandler;
  cron?: string;
  formInput?: ChannelApiResponse;
};

describe("PulsesListSidebar", () => {
  const setup = ({
    handler,
    cron = "0 0 * * * ? *",
    formInput = { channels: {} },
  }: SetupOpts) => {
    const pulse = createMockDashboardNotification({
      id: 1,
      handlers: [handler],
      subscriptions: [
        createMockNotificationCronSubscription({ cron_schedule: cron }),
      ],
    });
    const editPulse = jest.fn();

    renderWithProviders(
      <PulsesListSidebar
        pulses={[pulse]}
        users={[]}
        formInput={formInput}
        createSubscription={jest.fn()}
        onCancel={jest.fn()}
        editPulse={editPulse}
      />,
    );

    return { pulse, editPulse };
  };

  const recipient = createMockNotificationRecipientUser({
    user: createMockUserInfo({ common_name: "Ada Lovelace" }),
  });

  it("shows the custom subject of an email subscription", () => {
    setup({
      handler: createMockNotificationDashboardHandlerEmail({
        recipients: [recipient],
        details: createMockNotificationHandlerDetails({
          subject: "Weekly revenue",
        }),
      }),
    });

    expect(screen.getByText("Weekly revenue")).toBeInTheDocument();
    expect(screen.getByText("Ada Lovelace")).toBeInTheDocument();
  });

  it("shows only the recipients when no subject is set", () => {
    setup({
      handler: createMockNotificationDashboardHandlerEmail({
        recipients: [recipient],
      }),
    });

    expect(screen.getAllByRole("listitem")).toHaveLength(1);
    expect(screen.getByRole("listitem")).toHaveTextContent("Ada Lovelace");
  });

  it("says how and when each subscription sends", () => {
    setup({
      handler: createMockNotificationHandlerSlack({
        recipients: [
          {
            type: "notification-recipient/raw-value",
            details: { value: "#sales" },
          },
        ],
      }),
      cron: "0 0 9 ? * 2 *",
    });

    expect(screen.getByText("Sent to #sales Monday at 9:00 AM")).toBeVisible();
  });

  it("describes a schedule the schedule form can't show in words", () => {
    setup({
      handler: createMockNotificationDashboardHandlerEmail(),
      cron: "0 0/5 * * * ? *",
    });

    expect(screen.getByText("Emailed every 5 minutes")).toBeVisible();
  });

  it("opens the edit form of an email subscription whose channel is not configured", async () => {
    const { pulse, editPulse } = setup({
      handler: createMockNotificationDashboardHandlerEmail(),
      cron: "0 0 8 * * ? *",
      formInput: UNCONFIGURED_EMAIL,
    });

    await userEvent.click(screen.getByText("Emailed daily at 8:00 AM"));

    expect(editPulse).toHaveBeenCalledTimes(1);
    expect(editPulse).toHaveBeenCalledWith(pulse, pulse.handlers[0]);
  });

  it("does not open an edit form for a channel the form input leaves out", async () => {
    const { editPulse } = setup({
      handler: createMockNotificationDashboardHandlerEmail(),
    });

    await userEvent.click(screen.getByText("Emailed hourly"));

    expect(editPulse).not.toHaveBeenCalled();
  });
});
