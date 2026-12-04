import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupChannelUsageInfoEndpoint,
  setupUpdateChannelEndpoint,
} from "__support__/server-mocks/channel";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import type {
  NotificationChannel,
  NotificationChannelUsageInfo,
} from "metabase-types/api";
import {
  createMockChannel,
  createMockChannelUsageInfo,
} from "metabase-types/api/mocks/channel";

import { EditWebhookModal } from "./EditWebhookModal";

interface SetupOpts {
  usageInfo: NotificationChannelUsageInfo;
}

const setup = ({ usageInfo }: SetupOpts) => {
  const channel = createMockChannel();
  const onClose = jest.fn<void, []>();

  setupChannelUsageInfoEndpoint(channel.id, usageInfo);
  setupUpdateChannelEndpoint(channel);

  renderWithProviders(
    <EditWebhookModal isOpen onClose={onClose} channel={channel} />,
  );

  return { channel, onClose };
};

const getDeleteRequests = (channel: NotificationChannel) =>
  fetchMock.callHistory.calls(`path:/api/channel/${channel.id}`, {
    method: "PUT",
  });

describe("EditWebhookModal", () => {
  it("should say which alerts lose the webhook and stop before it deletes the webhook", async () => {
    const { channel, onClose } = setup({
      usageInfo: createMockChannelUsageInfo({
        notifications: 3,
        notifications_with_no_other_destination: 2,
      }),
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Delete this destination/ }),
    );

    const confirmation = await screen.findByTestId("confirm-modal");
    expect(
      within(confirmation).getByText("Delete this webhook?"),
    ).toBeInTheDocument();
    expect(
      within(confirmation).getByText(
        "This webhook will be removed from 3 alerts. 2 alerts have no other destination and will stop. You can't undo this.",
      ),
    ).toBeInTheDocument();
    expect(getDeleteRequests(channel)).toHaveLength(0);

    await userEvent.click(
      within(confirmation).getByRole("button", { name: "Delete" }),
    );

    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    const deleteRequests = getDeleteRequests(channel);
    expect(deleteRequests).toHaveLength(1);
    const deleteBody: unknown = await deleteRequests[0].request?.json();
    expect(deleteBody).toEqual({ active: false });
  });

  it("should keep the webhook when the deletion is cancelled", async () => {
    const { channel, onClose } = setup({
      usageInfo: createMockChannelUsageInfo({
        notifications: 1,
        notifications_with_no_other_destination: 1,
      }),
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Delete this destination/ }),
    );

    const confirmation = await screen.findByTestId("confirm-modal");
    await userEvent.click(
      within(confirmation).getByRole("button", { name: "Cancel" }),
    );

    await waitFor(() =>
      expect(screen.queryByTestId("confirm-modal")).not.toBeInTheDocument(),
    );
    expect(getDeleteRequests(channel)).toHaveLength(0);
    expect(onClose).not.toHaveBeenCalled();
  });
});
