import cx from "classnames";
import { useEffect } from "react";
import { t } from "ttag";

import { Schedule } from "metabase/common/components/Schedule";
import type { ScheduleValue } from "metabase/common/components/Schedule/domain";
import { SendTestPulse } from "metabase/common/components/SendTestPulse";
import { Sidebar } from "metabase/common/components/Sidebar";
import CS from "metabase/css/core/index.css";
import { canAccessSettings, getUser } from "metabase/current-user";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import { RecipientPicker } from "metabase/notifications/channels/RecipientPicker";
import {
  type DashboardNotificationDraft,
  type DashboardSubscriptionDraft,
  getHandlerDetails,
  getShownRecipients,
  isHandlerTargetValid,
  isSubscriptionDraftValid,
} from "metabase/notifications/dashboard-subscription";
import {
  getScheduleDefaultsWithoutHour,
  toScheduleSettings,
} from "metabase/notifications/utils";
import { PLUGIN_DASHBOARD_SUBSCRIPTION_PARAMETERS_SECTION_OVERRIDE } from "metabase/plugins";
import type { RecipientPickerValue } from "metabase/pulse";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { getSetting } from "metabase/settings";
import {
  Icon,
  Input,
  Stack,
  Switch,
  Text,
  TextInput,
  Title,
} from "metabase/ui";
import type { UiParameter } from "metabase-lib/v1/parameters/types";
import {
  type ChannelApiResponse,
  type ChannelSpec,
  type Dashboard,
  DataPermissionValue,
  type NotificationDashboardHandlerEmail,
  type ScheduleSettings,
  type SendNotificationResponse,
  type SubscriptionSupportingCard,
  type User,
} from "metabase-types/api";

import S from "./AddEditSidebar.module.css";
import { CaveatMessage } from "./CaveatMessage";
import DefaultParametersSection from "./DefaultParametersSection";
import { DeleteSubscriptionAction } from "./DeleteSubscriptionAction";
import { EmailAttachmentPicker } from "./EmailAttachmentPicker";
import { getSubscriptionScheduleDescription } from "./utils";

const SUBJECT_MAX_LENGTH = 255;

interface AddEditEmailSidebarProps {
  pulse: DashboardSubscriptionDraft;
  formInput: ChannelApiResponse;
  handler: NotificationDashboardHandlerEmail;
  channelSpec: ChannelSpec;
  cards: SubscriptionSupportingCard[];
  users: User[];
  parameters: UiParameter[];
  hiddenParameters?: string;
  dashboard: Dashboard;
  handleSave: () => void;
  onCancel: () => void;
  onHandlerChange: (handler: NotificationDashboardHandlerEmail) => void;
  onRecipientsChange: (recipients: RecipientPickerValue[]) => void;
  onScheduleChange: (schedule: ScheduleSettings) => void;
  testPulse: () => Promise<SendNotificationResponse | undefined>;
  toggleSkipIfEmpty: () => void;
  setNotification: (notification: DashboardNotificationDraft) => void;
  handleArchive: () => void;
  setPulseParameters: (parameters: UiParameter[]) => void;
}

export const AddEditEmailSidebar = ({
  pulse,
  formInput,
  handler,
  channelSpec,
  cards,
  users,
  parameters,
  hiddenParameters,
  dashboard,

  // form callbacks
  handleSave,
  onCancel,
  onHandlerChange,
  onRecipientsChange,
  onScheduleChange,
  testPulse,
  toggleSkipIfEmpty,
  setNotification,
  handleArchive,
  setPulseParameters,
}: AddEditEmailSidebarProps) => {
  const isValid = isSubscriptionDraftValid(pulse, formInput.channels);
  const hasValidTarget = isHandlerTargetValid(handler, formInput.channels);
  const isNewSubscription = pulse.notification.id == null;
  const userCanAccessSettings = useSelector(canAccessSettings);
  const currentUser = useSelector(getUser);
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

  // a new subscription in the SDK goes to the current user only; an existing
  // one keeps its recipients
  useEffect(() => {
    if (isEmbeddingSdk() && isNewSubscription && currentUser != null) {
      onRecipientsChange([currentUser]);
    }
  }, [currentUser, isNewSubscription, onRecipientsChange]);

  return (
    <Sidebar
      isCloseDisabled={!isValid}
      onClose={handleSave}
      onCancel={onCancel}
    >
      <div className={cx(CS.pt3, CS.px4, CS.flex, CS.alignCenter)}>
        <Icon name="mail" className={CS.mr1} size={21} />
        <Title order={4}>{t`Email this dashboard`}</Title>
      </div>
      {isEmbeddingSdk() ? null : <CaveatMessage />}
      <div
        className={cx(CS.my2, CS.px4, CS.fullHeight, CS.flex, CS.flexColumn)}
      >
        {isEmbeddingSdk() ? null : (
          <div>
            <Input.Label>{t`To`}</Input.Label>
            <RecipientPicker
              autoFocus={false}
              recipients={getShownRecipients(handler, users)}
              users={users}
              onRecipientsChange={onRecipientsChange}
              invalidRecipientText={(domains) =>
                userCanAccessSettings
                  ? t`You're only allowed to email subscriptions to addresses ending in ${domains}`
                  : t`You're only allowed to email subscriptions to allowed domains`
              }
            />
          </div>
        )}
        <TextInput
          mt="lg"
          label={t`Subject`}
          placeholder={dashboard.name}
          value={handler.details?.subject ?? ""}
          maxLength={SUBJECT_MAX_LENGTH}
          onChange={({ target: { value } }) =>
            onHandlerChange({
              ...handler,
              details: {
                ...getHandlerDetails(handler.details),
                subject: value.trim() ? value : null,
              },
            })
          }
        />
        <Schedule
          mt="lg"
          value={pulse.schedule}
          scheduleOptions={channelSpec.schedules}
          verb={t`Sent`}
          getDefaults={getScheduleDefaultsWithoutHour}
          renderScheduleDescription={renderScheduleDescription}
          onScheduleChange={({ value }) =>
            onScheduleChange(toScheduleSettings(value))
          }
        />
        <div className={cx(CS.py2)}>
          <SendTestPulse
            testPulse={testPulse}
            normalText={t`Send email now`}
            successText={t`Email sent`}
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
          <EmailAttachmentPicker
            cards={cards}
            notification={pulse.notification}
            setNotification={setNotification}
            allowDownload={allowDownload}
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
