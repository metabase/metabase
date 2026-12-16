import { t } from "ttag";

import {
  DetailsTable,
  SidebarSection,
} from "metabase/common/components/DetailSidebar";
import { summarizeChannels } from "metabase/monitor/tools/notifications/utils";
import { Flex, Stack, Text } from "metabase/ui";
import type { AdminNotification } from "metabase-types/api";
import { isDashboardNotification } from "metabase-types/guards";

import { trackAlertsManagementRunHistoryViewAllClicked } from "../analytics";

import { DetailsSection } from "./DetailsSection";
import { NotificationRunSummaryLog } from "./NotificationRunSummaryLog";
import type { NotificationRunTarget, SidebarBodyProps } from "./types";
import {
  getEmailRecipientLabel,
  getEmailRowText,
  getSlackChannelLabel,
} from "./utils";

const getRunTarget = (notification: AdminNotification): NotificationRunTarget =>
  isDashboardNotification(notification)
    ? {
        runType: "subscription",
        entityType: "dashboard",
        // string ids belong to x-ray dashboards, which have no subscriptions
        entityId:
          typeof notification.payload.dashboard_id === "number"
            ? notification.payload.dashboard_id
            : undefined,
      }
    : {
        runType: "alert",
        entityType: "card",
        entityId: notification.payload?.card_id,
      };

export const SidebarBody = ({
  notification,
  isDetailFetching,
  detail,
}: SidebarBodyProps) => {
  const channelSummaries = summarizeChannels(notification);
  const emailSummary = channelSummaries["channel/email"];
  const slackSummary = channelSummaries["channel/slack"];
  const emailRecipientCount = emailSummary.count;
  const slackChannelCount = slackSummary.count;
  const webhookCount = channelSummaries["channel/http"].count;

  const runTarget = getRunTarget(notification);

  return (
    <Stack gap="xxl">
      <DetailsSection
        notification={notification}
        emailRecipientCount={emailRecipientCount}
        slackChannelCount={slackChannelCount}
        webhookCount={webhookCount}
      />
      <NotificationRunSummaryLog
        title={t`Check history`}
        runs={detail?.check_history}
        isLoading={isDetailFetching}
        runTarget={runTarget}
        onViewAllClick={() =>
          trackAlertsManagementRunHistoryViewAllClicked(
            runTarget.entityId,
            "check",
          )
        }
      />
      <NotificationRunSummaryLog
        title={t`Send history`}
        runs={detail?.send_history}
        isLoading={isDetailFetching}
        runTarget={runTarget}
        onViewAllClick={() =>
          trackAlertsManagementRunHistoryViewAllClicked(
            runTarget.entityId,
            "send",
          )
        }
      />
      {emailRecipientCount > 0 && (
        <SidebarSection title={getEmailRecipientLabel(emailRecipientCount)}>
          <DetailsTable>
            {emailSummary.recipients.map((recipient, index) => {
              const { name, email } = getEmailRowText(recipient);
              return (
                <Flex
                  key={recipient.id ?? index}
                  align="center"
                  justify="space-between"
                  px="lg"
                  py="sm"
                  gap="sm"
                >
                  <Text size="md" c="text-primary">
                    {name}
                  </Text>
                  {email && (
                    <Text size="md" c="text-secondary">
                      {email}
                    </Text>
                  )}
                </Flex>
              );
            })}
          </DetailsTable>
        </SidebarSection>
      )}
      {slackChannelCount > 0 && (
        <SidebarSection title={getSlackChannelLabel(slackChannelCount)}>
          <DetailsTable>
            {slackSummary.recipients.map((recipient, index) => (
              <Flex key={recipient.id ?? index} align="center" px="lg" py="sm">
                <Text size="md" c="text-primary">
                  {recipient.details.value}
                </Text>
              </Flex>
            ))}
          </DetailsTable>
        </SidebarSection>
      )}
    </Stack>
  );
};
