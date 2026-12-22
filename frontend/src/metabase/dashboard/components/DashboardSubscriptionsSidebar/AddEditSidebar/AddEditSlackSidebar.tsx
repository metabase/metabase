import cx from "classnames";
import { t } from "ttag";

import { Schedule } from "metabase/common/components/Schedule/Schedule";
import type { ScheduleValue } from "metabase/common/components/Schedule/domain";
import { SendTestPulse } from "metabase/common/components/SendTestPulse";
import { Sidebar } from "metabase/common/components/Sidebar";
import CS from "metabase/css/core/index.css";
import { SlackChannelFieldNew } from "metabase/notifications/channels/SlackChannelFieldNew";
import {
  type DashboardSubscriptionDraft,
  getHandlerDetails,
  isHandlerTargetValid,
  isSubscriptionDraftValid,
} from "metabase/notifications/dashboard-subscription";
import {
  getScheduleDefaultsWithoutHour,
  toScheduleSettings,
} from "metabase/notifications/utils";
import { PLUGIN_DASHBOARD_SUBSCRIPTION_PARAMETERS_SECTION_OVERRIDE } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { getSetting } from "metabase/settings";
import { Icon, Stack, Switch, Text, Title } from "metabase/ui";
import type { UiParameter } from "metabase-lib/v1/parameters/types";
import {
  type ChannelApiResponse,
  type ChannelSpec,
  type Dashboard,
  DataPermissionValue,
  type NotificationHandlerSlack,
  type ScheduleSettings,
  type SendNotificationResponse,
  type SubscriptionSupportingCard,
} from "metabase-types/api";

import S from "./AddEditSidebar.module.css";
import { CaveatMessage } from "./CaveatMessage";
import DefaultParametersSection from "./DefaultParametersSection";
import { DeleteSubscriptionAction } from "./DeleteSubscriptionAction";
import { getSubscriptionScheduleDescription } from "./utils";

interface AddEditSlackSidebarProps {
  pulse: DashboardSubscriptionDraft;
  formInput: ChannelApiResponse;
  handler: NotificationHandlerSlack;
  channelSpec: ChannelSpec;
  cards: SubscriptionSupportingCard[];
  parameters: UiParameter[];
  hiddenParameters?: string;
  dashboard: Dashboard;
  handleSave: () => void;
  onCancel: () => void;
  onHandlerChange: (handler: NotificationHandlerSlack) => void;
  onScheduleChange: (schedule: ScheduleSettings) => void;
  testPulse: () => Promise<SendNotificationResponse | undefined>;
  toggleSkipIfEmpty: () => void;
  handleArchive: () => void;
  setPulseParameters: (parameters: UiParameter[]) => void;
}

export const AddEditSlackSidebar = ({
  pulse,
  formInput,
  handler,
  channelSpec,
  cards,
  parameters,
  hiddenParameters,
  dashboard,
  // form callbacks
  handleSave,
  onCancel,
  onHandlerChange,
  onScheduleChange,
  testPulse,
  toggleSkipIfEmpty,
  handleArchive,
  setPulseParameters,
}: AddEditSlackSidebarProps) => {
  const isValid = isSubscriptionDraftValid(pulse, formInput.channels);
  const hasValidTarget = isHandlerTargetValid(handler, formInput.channels);
  const applicationName = useSelector(getApplicationName);
  const timezone = useSelector((state) =>
    getSetting(state, "report-timezone-short"),
  );

  const renderScheduleDescription = (value: ScheduleValue) => {
    const description = getSubscriptionScheduleDescription({
      schedule: toScheduleSettings(value),
      channelSpec,
      applicationName,
      timezone,
    });
    return description ? <Text c="text-secondary">{description}</Text> : null;
  };

  // Return true if the results of all cards can be downloaded
  const allowDownload = cards.every(
    (card) => card.download_perms !== DataPermissionValue.NONE,
  );

  // Whether to share a server-rendered PDF of the whole dashboard to the channel.
  const includePdf = allowDownload && !!handler.details?.include_pdf;

  const handleToggleIncludePdf = (checked: boolean) => {
    onHandlerChange({
      ...handler,
      details: { ...getHandlerDetails(handler.details), include_pdf: checked },
    });
  };

  return (
    <Sidebar
      isCloseDisabled={!isValid}
      onClose={handleSave}
      onCancel={onCancel}
    >
      <div className={cx(CS.pt4, CS.flex, CS.alignCenter, CS.px4)}>
        <Icon name="slack" className={CS.mr1} size={21} />
        <Title order={4}>{t`Send this dashboard to Slack`}</Title>
      </div>
      <CaveatMessage />
      <div
        className={cx(CS.my2, CS.px4, CS.fullHeight, CS.flex, CS.flexColumn)}
      >
        {channelSpec.fields && (
          <SlackChannelFieldNew
            channel={handler}
            channelSpec={channelSpec}
            onChange={onHandlerChange}
          />
        )}
        <Schedule
          mt="lg"
          value={pulse.schedule}
          scheduleOptions={channelSpec.schedules}
          verb={t`Send`}
          getDefaults={getScheduleDefaultsWithoutHour}
          renderScheduleDescription={renderScheduleDescription}
          onScheduleChange={({ value }) =>
            onScheduleChange(toScheduleSettings(value))
          }
        />
        <div className={cx(CS.pt2, CS.pb1)}>
          <SendTestPulse
            testPulse={testPulse}
            normalText={t`Send to Slack now`}
            successText={t`Slack sent`}
            disabled={!hasValidTarget}
          />
        </div>

        {PLUGIN_DASHBOARD_SUBSCRIPTION_PARAMETERS_SECTION_OVERRIDE.Component ? (
          <PLUGIN_DASHBOARD_SUBSCRIPTION_PARAMETERS_SECTION_OVERRIDE.Component
            className={cx(CS.py3, CS.mt2, CS.borderTop)}
            parameters={parameters}
            hiddenParameters={hiddenParameters}
            dashboard={dashboard}
            subscriptionParameters={pulse.notification.payload.parameters ?? []}
            setPulseParameters={setPulseParameters}
          />
        ) : (
          <DefaultParametersSection
            className={cx(CS.py3, CS.mt2, CS.borderTop)}
            parameters={parameters}
          />
        )}
        <Stack gap="lg" py="xl" className={CS.borderTop}>
          <Switch
            checked={pulse.notification.payload.skip_if_empty || false}
            onChange={toggleSkipIfEmpty}
            label={
              <Text fw="bold">{t`Don't send if there aren't results`}</Text>
            }
            labelPosition="left"
            classNames={{
              body: S.SwitchBody,
            }}
          />

          <Switch
            aria-label={t`Send dashboard as PDF`}
            checked={includePdf}
            onChange={(e) => handleToggleIncludePdf(e.target.checked)}
            disabled={!allowDownload}
            labelPosition="left"
            classNames={{
              body: S.SwitchBody,
              input: S.SwitchInput,
            }}
            label={<Text fw="bold">{t`Send dashboard as PDF`}</Text>}
          />
        </Stack>
        {pulse.notification.id != null && (
          <DeleteSubscriptionAction
            pulse={pulse}
            dashboardName={dashboard.name}
            handleArchive={handleArchive}
          />
        )}
      </div>
    </Sidebar>
  );
};
