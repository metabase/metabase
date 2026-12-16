import { t } from "ttag";

import {
  DetailsRow,
  DetailsTable,
  SidebarSection,
} from "metabase/common/components/DetailSidebar";
import { Link as MBLink } from "metabase/common/components/Link";
import { formatSubscriptionSchedule } from "metabase/notifications/utils";
import * as Urls from "metabase/urls";
import type {
  AdminCardNotification,
  AdminDashboardNotification,
} from "metabase-types/api";
import { isDashboardNotification } from "metabase-types/guards";

import { NotificationSummary } from "../NotificationSummary";

import type { DetailsSectionProps } from "./types";
import { formatChannelSummary } from "./utils";

export const DetailsSection = ({
  notification,
  emailRecipientCount,
  slackChannelCount,
  webhookCount,
}: DetailsSectionProps) => {
  const channelSummary = formatChannelSummary({
    emailRecipientCount,
    slackChannelCount,
    webhookCount,
  });
  const creator = notification.creator;
  const ownerName = creator?.common_name ?? creator?.email ?? t`Unknown`;

  return (
    <SidebarSection title={t`Details`}>
      <DetailsTable>
        {isDashboardNotification(notification) ? (
          <DashboardRows notification={notification} />
        ) : (
          <QuestionRow notification={notification} />
        )}
        <DetailsRow label={t`Owner`} value={ownerName} />
        <DetailsRow
          label={t`Channel`}
          value={channelSummary || t`No channels`}
        />
        <DetailsRow
          label={t`Last checked`}
          value={
            <NotificationSummary
              run={notification.last_check}
              isCompact={false}
            />
          }
        />
        <DetailsRow
          label={t`Last send attempt`}
          value={
            <NotificationSummary
              run={notification.last_send}
              isCompact={false}
            />
          }
        />
      </DetailsTable>
    </SidebarSection>
  );
};

const QuestionRow = ({
  notification,
}: {
  notification: AdminCardNotification;
}) => {
  const cardId = notification.payload?.card_id;
  const cardName = notification.payload?.card?.name;
  return (
    <DetailsRow
      label={t`Question`}
      value={
        cardName ? (
          <MBLink
            variant="brandBold"
            to={Urls.card({ id: cardId, name: cardName })}
          >
            {cardName}
          </MBLink>
        ) : (
          t`Unknown`
        )
      }
      bold
    />
  );
};

const DashboardRows = ({
  notification,
}: {
  notification: AdminDashboardNotification;
}) => {
  const dashboardId = notification.payload.dashboard_id;
  const dashboardName =
    notification.payload.dashboard?.name ?? notification.dashboard_name;
  const [subscription] = notification.subscriptions;
  const schedule = subscription
    ? formatSubscriptionSchedule(subscription)
    : null;
  return (
    <>
      <DetailsRow
        label={t`Dashboard`}
        value={
          dashboardName ? (
            <MBLink
              variant="brandBold"
              to={Urls.dashboard({ id: dashboardId, name: dashboardName })}
            >
              {dashboardName}
            </MBLink>
          ) : (
            t`Unknown`
          )
        }
        bold
      />
      {schedule && <DetailsRow label={t`Schedule`} value={schedule} />}
    </>
  );
};
