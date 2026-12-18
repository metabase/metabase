import { t } from "ttag";

import {
  skipToken,
  useGetNotificationQuery,
  useUpdateNotificationMutation,
} from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useToast } from "metabase/common/hooks/use-toast";
import { DeleteAlertConfirmModal } from "metabase/notifications/modals/DeleteAlertConfirmModal";
import { useSearchParams } from "metabase/router";
import type {
  Notification,
  UpdateNotificationRequest,
} from "metabase-types/api";
import { isCardNotification } from "metabase-types/guards";

import { getAlertId } from "../../selectors";

type DeleteAlertModalProps = {
  params: {
    alertId?: string;
  };
  onClose: () => void;
};

export const DeleteAlertModal = ({
  params,
  onClose,
}: DeleteAlertModalProps) => {
  const id = getAlertId(params?.alertId);

  const [sendToast] = useToast();
  const [searchParams] = useSearchParams();

  const hasUnsubscribed = Boolean(searchParams.get("unsubscribed"));

  const {
    data: notification,
    isLoading,
    error,
  } = useGetNotificationQuery(id || skipToken);
  const [updateNotification] = useUpdateNotificationMutation();

  const handleDelete = async (itemToDelete: Notification) => {
    const result = await updateNotification(getArchiveRequest(itemToDelete));

    if (result.error) {
      sendToast({
        variant: "negative",
        message: t`An error occurred`,
      });
      return;
    }

    sendToast({
      message:
        itemToDelete.payload_type === "notification/dashboard"
          ? t`The subscription was successfully deleted.`
          : t`The alert was successfully deleted.`,
    });
    onClose();
  };

  return (
    <LoadingAndErrorWrapper loading={isLoading} error={error}>
      {() =>
        notification ? (
          <DeleteAlertConfirmModal
            title={
              hasUnsubscribed
                ? getUnsubscribedTitle(notification.payload_type)
                : undefined
            }
            payloadType={notification.payload_type}
            onConfirm={() => handleDelete(notification)}
            onClose={onClose}
          />
        ) : (
          <div>{t`Not found`}</div>
        )
      }
    </LoadingAndErrorWrapper>
  );
};

const getUnsubscribedTitle = (payloadType: Notification["payload_type"]) =>
  payloadType === "notification/dashboard"
    ? t`You’re unsubscribed. Delete this subscription as well?`
    : t`You’re unsubscribed. Delete this alert as well?`;

const getArchiveRequest = (
  notification: Notification,
): UpdateNotificationRequest => {
  if (isCardNotification(notification)) {
    return { ...notification, active: false };
  }

  // the server stores exactly one subscription on a dashboard notification
  const [subscription] = notification.subscriptions;
  return { ...notification, active: false, subscriptions: [subscription] };
};
