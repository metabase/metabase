import userEvent from "@testing-library/user-event";

import { findRequestBodies } from "__support__/server-mocks";
import {
  setupChannelUsageInfoEndpoint,
  setupUpdateChannelEndpoint,
} from "__support__/server-mocks/channel";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import { defer } from "metabase/utils/promise";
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
  usageInfo?:
    | NotificationChannelUsageInfo
    | Promise<NotificationChannelUsageInfo>;
  usageInfoErrorMessage?: string;
  deleteResponse?: Promise<NotificationChannel>;
  deleteErrorMessage?: string;
}

const setup = ({
  usageInfo = createMockChannelUsageInfo(),
  usageInfoErrorMessage,
  deleteResponse,
  deleteErrorMessage,
}: SetupOpts = {}) => {
  const channel = createMockChannel();
  const onClose = jest.fn<void, []>();

  setupChannelUsageInfoEndpoint(channel.id, usageInfo, {
    error: usageInfoErrorMessage,
  });
  setupUpdateChannelEndpoint(channel, {
    error: deleteErrorMessage,
    response: deleteResponse,
  });

  renderWithProviders(
    <>
      <EditWebhookModal isOpen onClose={onClose} channel={channel} />
      <UndoListing />
    </>,
  );

  return { channel, onClose };
};

const getDeleteRequestBodies = (channel: NotificationChannel) =>
  findRequestBodies({ method: "PUT", urlSuffix: `/api/channel/${channel.id}` });

describe("EditWebhookModal", () => {
  it("should say which alerts lose the webhook and stop before it deletes the webhook", async () => {
    const { channel, onClose } = setup({
      usageInfo: createMockChannelUsageInfo({
        notifications: 3,
        notifications_with_no_other_destination: 2,
      }),
    });

    await userEvent.click(
      screen.getByRole("button", { name: /Delete this destination/ }),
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
    expect(await getDeleteRequestBodies(channel)).toEqual([]);

    await userEvent.click(
      within(confirmation).getByRole("button", { name: "Delete" }),
    );

    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(await getDeleteRequestBodies(channel)).toEqual([{ active: false }]);
  });

  it("should keep the webhook when the deletion is cancelled", async () => {
    const { channel, onClose } = setup({
      usageInfo: createMockChannelUsageInfo({
        notifications: 1,
        notifications_with_no_other_destination: 1,
      }),
    });

    await userEvent.click(
      screen.getByRole("button", { name: /Delete this destination/ }),
    );

    const confirmation = await screen.findByTestId("confirm-modal");
    await userEvent.click(
      within(confirmation).getByRole("button", { name: "Cancel" }),
    );

    await waitFor(() =>
      expect(screen.queryByTestId("confirm-modal")).not.toBeInTheDocument(),
    );
    expect(await getDeleteRequestBodies(channel)).toEqual([]);
    expect(onClose).not.toHaveBeenCalled();
  });

  it("should show the error and no confirmation when the counts cannot be loaded", async () => {
    const { channel } = setup({
      usageInfoErrorMessage:
        "Webhooks can only be changed in the default worktree.",
    });

    await userEvent.click(
      screen.getByRole("button", { name: /Delete this destination/ }),
    );

    expect(
      within(await screen.findByTestId("toast-undo")).getByText(
        "Webhooks can only be changed in the default worktree.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("confirm-modal")).not.toBeInTheDocument();
    expect(await getDeleteRequestBodies(channel)).toEqual([]);
  });

  it("should show the error and keep the webhook modal open when the delete fails", async () => {
    const { onClose } = setup({
      deleteErrorMessage: "The webhook could not be deleted.",
    });

    await userEvent.click(
      screen.getByRole("button", { name: /Delete this destination/ }),
    );
    await userEvent.click(
      within(await screen.findByTestId("confirm-modal")).getByRole("button", {
        name: "Delete",
      }),
    );

    expect(
      within(await screen.findByTestId("toast-undo")).getByText(
        "The webhook could not be deleted.",
      ),
    ).toBeInTheDocument();
    expect(onClose).not.toHaveBeenCalled();
  });
  it("should disable the delete button while the counts load and while the delete runs", async () => {
    const usageInfo = defer<NotificationChannelUsageInfo>();
    const deleted = defer<NotificationChannel>();
    const { channel, onClose } = setup({
      usageInfo: usageInfo.promise,
      deleteResponse: deleted.promise,
    });
    const getDeleteButton = () =>
      screen.getByRole("button", {
        name: /Delete this destination/,
        hidden: true,
      });

    await userEvent.click(getDeleteButton());
    await waitFor(() => expect(getDeleteButton()).toBeDisabled());

    usageInfo.resolve(createMockChannelUsageInfo());
    const confirmation = await screen.findByTestId("confirm-modal");
    expect(getDeleteButton()).toBeEnabled();

    await userEvent.click(
      within(confirmation).getByRole("button", { name: "Delete" }),
    );
    await waitFor(() => expect(getDeleteButton()).toBeDisabled());
    expect(onClose).not.toHaveBeenCalled();

    deleted.resolve(channel);
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(await getDeleteRequestBodies(channel)).toEqual([{ active: false }]);
  });
});
