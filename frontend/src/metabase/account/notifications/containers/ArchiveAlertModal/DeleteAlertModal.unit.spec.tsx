import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGetNotificationEndpoint,
  setupUpdateNotificationEndpoint,
} from "__support__/server-mocks/notification";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import type { Notification } from "metabase-types/api";
import {
  createMockDashboardNotification,
  createMockNotification,
} from "metabase-types/api/mocks";

import { DeleteAlertModal } from "./DeleteAlertModal";

const ALERT = createMockNotification({ id: 10 });
const SUBSCRIPTION = createMockDashboardNotification({ id: 11 });

type SetupOpts = {
  notification: Notification;
  hasUnsubscribed?: boolean;
};

const setup = ({ notification, hasUnsubscribed = false }: SetupOpts) => {
  setupGetNotificationEndpoint(notification);
  setupUpdateNotificationEndpoint(notification);
  const onClose = jest.fn<void, []>();

  renderWithProviders(
    <>
      <DeleteAlertModal
        params={{ alertId: String(notification.id) }}
        onClose={onClose}
      />
      <UndoListing />
    </>,
    {
      withRouter: true,
      initialRoute: hasUnsubscribed ? "/?unsubscribed=true" : "/",
    },
  );

  return { onClose };
};

const getUpdateRequestBody = async (notification: Notification) => {
  const call = fetchMock.callHistory.lastCall(
    `path:/api/notification/${notification.id}`,
    { method: "PUT" },
  );
  const body: unknown = await call?.request?.json();
  return body;
};

describe("DeleteAlertModal", () => {
  it.each([
    {
      notification: ALERT,
      title: "Delete this alert?",
      toast: "The alert was successfully deleted.",
    },
    {
      notification: SUBSCRIPTION,
      title: "Delete this subscription?",
      toast: "The subscription was successfully deleted.",
    },
  ])(
    "archives a $notification.payload_type notification with matching wording",
    async ({ notification, title, toast }) => {
      const { onClose } = setup({ notification });

      expect(await screen.findByText(title)).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Delete it" }));

      await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
      expect(await getUpdateRequestBody(notification)).toMatchObject({
        id: notification.id,
        payload_type: notification.payload_type,
        active: false,
      });
      expect(await screen.findByText(toast)).toBeInTheDocument();
    },
  );

  it.each([
    {
      notification: ALERT,
      title: "You’re unsubscribed. Delete this alert as well?",
    },
    {
      notification: SUBSCRIPTION,
      title: "You’re unsubscribed. Delete this subscription as well?",
    },
  ])(
    "asks a creator who just unsubscribed from a $notification.payload_type notification",
    async ({ notification, title }) => {
      setup({ notification, hasUnsubscribed: true });

      expect(await screen.findByText(title)).toBeInTheDocument();
    },
  );
});
