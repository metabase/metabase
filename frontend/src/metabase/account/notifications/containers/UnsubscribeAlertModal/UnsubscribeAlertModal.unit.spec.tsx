import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGetNotificationEndpoint,
  setupUnsubscribeFromNotificationEndpoint,
} from "__support__/server-mocks/notification";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { DashboardNotification, Notification } from "metabase-types/api";
import {
  createMockDashboardNotification,
  createMockNotification,
  createMockUser,
  createMockUserInfo,
} from "metabase-types/api/mocks";

import { UnsubscribeAlertModal } from "./UnsubscribeAlertModal";

const CURRENT_USER = createMockUser({ id: 1 });
const OTHER_USER = createMockUser({ id: 2 });

const createAlert = (creatorId: number) =>
  createMockNotification({
    id: 10,
    creator: createMockUserInfo({ id: creatorId }),
    creator_id: creatorId,
  });

const createSubscription = (
  creatorId: number,
  opts?: Partial<DashboardNotification>,
) =>
  createMockDashboardNotification({
    id: 11,
    creator: createMockUserInfo({ id: creatorId }),
    creator_id: creatorId,
    ...opts,
  });

type SetupOpts = {
  notification: Notification;
};

const setup = ({ notification }: SetupOpts) => {
  setupGetNotificationEndpoint(notification);
  setupUnsubscribeFromNotificationEndpoint(notification.id);
  const onClose = jest.fn<void, []>();

  const { router } = renderWithProviders(
    <UnsubscribeAlertModal
      params={{ alertId: String(notification.id) }}
      onClose={onClose}
    />,
    {
      withRouter: true,
      storeInitialState: createMockState({ currentUser: CURRENT_USER }),
    },
  );

  return { onClose, router };
};

const isUnsubscribeCalled = (notification: Notification) =>
  fetchMock.callHistory.called(
    `path:/api/notification/${notification.id}/unsubscribe`,
    { method: "POST" },
  );

describe("UnsubscribeAlertModal", () => {
  it.each([
    {
      notification: createAlert(OTHER_USER.id),
      message: "You’ll stop receiving this alert",
    },
    {
      notification: createSubscription(OTHER_USER.id),
      message: "You’ll stop receiving this subscription",
    },
  ])(
    "describes a $notification.payload_type notification",
    async ({ notification, message }) => {
      setup({ notification });

      expect(
        await screen.findByText(message, { exact: false }),
      ).toBeInTheDocument();
    },
  );

  it("unsubscribes a recipient from a dashboard subscription and closes", async () => {
    const notification = createSubscription(OTHER_USER.id);
    const { onClose, router } = setup({ notification });

    await userEvent.click(
      await screen.findByRole("button", { name: "Unsubscribe" }),
    );

    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(isUnsubscribeCalled(notification)).toBe(true);
    expect(router?.location.pathname).toBe("/");
  });

  it("offers the creator of a dashboard subscription to delete it after unsubscribing", async () => {
    const notification = createSubscription(CURRENT_USER.id);
    const { router } = setup({ notification });

    await userEvent.click(
      await screen.findByRole("button", { name: "Unsubscribe" }),
    );

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        `/account/notifications/alert/${notification.id}/archive`,
      ),
    );
    expect(router?.location.search).toBe("?unsubscribed=true");
    expect(isUnsubscribeCalled(notification)).toBe(true);
  });

  it("does not offer the creator to delete a subscription they cannot write", async () => {
    const notification = createSubscription(CURRENT_USER.id, {
      can_write: false,
    });
    const { onClose, router } = setup({ notification });

    await userEvent.click(
      await screen.findByRole("button", { name: "Unsubscribe" }),
    );

    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(isUnsubscribeCalled(notification)).toBe(true);
    expect(router?.location.pathname).toBe("/");
  });

  it("does not offer the creator to delete a subscription that others still receive", async () => {
    const notification = createSubscription(CURRENT_USER.id, {
      caller_is_recipient: true,
      has_other_recipients: true,
    });
    const { onClose, router } = setup({ notification });

    await userEvent.click(
      await screen.findByRole("button", { name: "Unsubscribe" }),
    );

    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(isUnsubscribeCalled(notification)).toBe(true);
    expect(router?.location.pathname).toBe("/");
  });
});
