import { useDisclosure } from "@mantine/hooks";
import cx from "classnames";
import type { ReactNode } from "react";
import { useState } from "react";
import { jt, msgid, ngettext, t } from "ttag";

import { getScheduleStrings } from "metabase/common/components/Schedule/strings";
import CS from "metabase/css/core/index.css";
import {
  type DashboardSubscriptionDraft,
  getShownHandlers,
  isShownRecipient,
} from "metabase/notifications/dashboard-subscription";
import { Button, Checkbox, Flex, Modal } from "metabase/ui";

function getConfirmItems({
  notification,
  schedule,
}: DashboardSubscriptionDraft): ReactNode[] {
  const { scheduleOptionNames } = getScheduleStrings();
  const scheduleTypeLabel = scheduleOptionNames[schedule.schedule_type];
  return getShownHandlers(notification.handlers).map((handler, index) =>
    handler.channel_type === "channel/email" ? (
      <span key={index}>
        {jt`This dashboard will no longer be emailed to ${(
          <strong key="msg">
            {((n) => ngettext(msgid`${n} address`, `${n} addresses`, n))(
              (handler.recipients ?? []).filter(isShownRecipient).length,
            )}
          </strong>
        )} ${<strong key="type">{scheduleTypeLabel}</strong>}`}
        .
      </span>
    ) : (
      <span key={index}>
        {jt`Slack channel ${(
          <strong key="msg">{handler.recipients?.[0]?.details.value}</strong>
        )} will no longer get this dashboard ${(
          <strong key="type">{scheduleTypeLabel}</strong>
        )}`}
        .
      </span>
    ),
  );
}

interface DeleteSubscriptionActionProps {
  pulse: DashboardSubscriptionDraft;
  dashboardName: string;
  handleArchive: () => void;
}

export function DeleteSubscriptionAction({
  pulse,
  dashboardName,
  handleArchive,
}: DeleteSubscriptionActionProps) {
  const [modalOpened, { open: openModal, close: closeModal }] =
    useDisclosure(false);
  const [checked, setChecked] = useState<Record<number, boolean>>({});

  const confirmItems = getConfirmItems(pulse);
  const confirmed = confirmItems.reduce(
    (acc, _item, index) => acc && checked[index],
    true,
  );

  const handleDelete = async () => {
    await handleArchive();
    closeModal();
  };

  if (pulse.notification.id == null || pulse.notification.active === false) {
    return null;
  }

  return (
    <>
      <Flex className={cx(CS.borderTop, CS.pt1, CS.pb3)} justify="flex-end">
        <Button variant="subtle" c="text-secondary" onClick={openModal}>
          {t`Delete this subscription`}
        </Button>
      </Flex>
      <Modal
        opened={modalOpened}
        onClose={closeModal}
        title={t`Delete this subscription to ${dashboardName}?`}
        size="lg"
        data-testid="delete-confirmation-modal-pulse"
      >
        <ul>
          {confirmItems.map((item, index) => (
            <li
              key={index}
              className={cx(
                CS.pb2,
                CS.mb2,
                CS.borderRowDivider,
                CS.flex,
                CS.alignCenter,
              )}
            >
              <Checkbox
                label={item}
                checked={checked[index]}
                onChange={(e) =>
                  setChecked({
                    ...checked,
                    [index]: e.currentTarget.checked,
                  })
                }
              />
            </li>
          ))}
        </ul>
        <Modal.Footer>
          <Button onClick={closeModal}>{t`Cancel`}</Button>
          <Button
            color={confirmed ? "negative" : undefined}
            variant="filled"
            onClick={handleDelete}
            disabled={!confirmed}
          >
            {t`Delete`}
          </Button>
        </Modal.Footer>
      </Modal>
    </>
  );
}
