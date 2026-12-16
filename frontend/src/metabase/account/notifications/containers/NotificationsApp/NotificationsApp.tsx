import type { JSX } from "react";
import { useMemo } from "react";

import { skipToken, useListNotificationsQuery } from "metabase/api";
import {
  canManageSubscriptions as canManageSubscriptionsSelector,
  getUser,
} from "metabase/current-user";
import type { NotificationListItem } from "metabase/notifications/types";
import { useSelector } from "metabase/redux";
import { Outlet, useNavigate } from "metabase/router";
import { parseTimestamp } from "metabase/utils/time-dayjs";
import type { Notification, User } from "metabase-types/api";
import {
  isCardNotification,
  isDashboardNotification,
} from "metabase-types/guards";

import { getArchiveUrl, getHelpUrl, getUnsubscribeUrl } from "../../actions";
import { NotificationList } from "../../components/NotificationList";

export const NotificationsApp = (): JSX.Element | null => {
  const user = useSelector(getUser);
  const canManageSubscriptions = useSelector(canManageSubscriptionsSelector);

  const navigate = useNavigate();

  const { data: alerts = [] } = useListNotificationsQuery(
    getListRequest(user, "notification/card"),
  );
  const { data: subscriptions = [] } = useListNotificationsQuery(
    getListRequest(user, "notification/dashboard"),
  );

  const items = useMemo(() => {
    const combinedItems: NotificationListItem[] = [
      ...alerts.filter(isCardNotification).map((alert) => ({
        item: alert,
        type: "question-notification" as const,
      })),
      ...subscriptions
        .filter(isDashboardNotification)
        .filter((subscription) => !subscription.payload.dashboard?.archived)
        .map((subscription) => ({
          item: subscription,
          type: "dashboard-notification" as const,
        })),
    ];

    return combinedItems.sort(
      (a, b) =>
        parseTimestamp(b.item.created_at).unix() -
        parseTimestamp(a.item.created_at).unix(),
    );
  }, [alerts, subscriptions]);

  const onHelp = () => navigate(getHelpUrl());
  const onUnsubscribe = ({ item, type }: NotificationListItem) =>
    navigate(getUnsubscribeUrl(item, type));
  const onArchive = ({ item, type }: NotificationListItem) =>
    navigate(getArchiveUrl(item, type));

  if (!user) {
    return null;
  }

  return (
    <NotificationList
      listItems={items}
      user={user}
      canManageSubscriptions={canManageSubscriptions}
      onHelp={onHelp}
      onUnsubscribe={onUnsubscribe}
      onArchive={onArchive}
    >
      <Outlet />
    </NotificationList>
  );
};

// Each payload type is requested on its own: without one, superusers also get
// system-event notifications.
const getListRequest = (
  user: User | null,
  payloadType: Notification["payload_type"],
) =>
  user
    ? {
        creator_or_recipient_id: user.id,
        include_inactive: false,
        payload_type: payloadType,
      }
    : skipToken;
