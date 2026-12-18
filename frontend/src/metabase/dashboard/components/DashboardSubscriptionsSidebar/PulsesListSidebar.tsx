import cx from "classnames";
import { t } from "ttag";

import { Sidebar } from "metabase/common/components/Sidebar";
import { Label } from "metabase/common/components/type/Label";
import { Subhead } from "metabase/common/components/type/Subhead";
import CS from "metabase/css/core/index.css";
import {
  getCronSchedule,
  getEditableHandler,
  getListedHandler,
  parseCronSchedule,
} from "metabase/notifications/dashboard-subscription";
import {
  buildFilterText,
  buildRecipientText,
  formatSubscriptionCronDelivery,
  formatSubscriptionDelivery,
} from "metabase/notifications/pulse/subscription-formatting";
import { connect } from "metabase/redux";
import type { State } from "metabase/redux/store";
import {
  ActionIcon,
  Card,
  Flex,
  Group,
  Icon,
  Stack,
  Text,
  Tooltip,
} from "metabase/ui";
import type { UiParameter } from "metabase-lib/v1/parameters/types";
import type {
  ChannelApiResponse,
  DashboardNotification,
  DashboardNotificationHandler,
  IconName,
  User,
} from "metabase-types/api";

import { getParameters } from "../../selectors";

import S from "./PulsesListSidebar.module.css";

type PulsesListSidebarOwnProps = {
  pulses: DashboardNotification[];
  users: User[];
  formInput: ChannelApiResponse;
  createSubscription: () => void;
  onCancel: () => void;
  editPulse: (
    pulse: DashboardNotification,
    handler: DashboardNotificationHandler,
  ) => void;
};

type PulsesListSidebarStateProps = {
  parameters: UiParameter[];
};

type PulsesListSidebarProps = PulsesListSidebarOwnProps &
  PulsesListSidebarStateProps;

const mapStateToProps = (state: State): PulsesListSidebarStateProps => {
  return {
    parameters: getParameters(state),
  };
};

export const PulsesListSidebar = connect(mapStateToProps)(_PulsesListSidebar);

function _PulsesListSidebar({
  pulses,
  users,
  formInput,
  createSubscription,
  onCancel,
  editPulse,
  parameters,
}: PulsesListSidebarProps) {
  const createSubscriptionLabel = t`Set up a new schedule`;
  const closeSidebarLabel = t`Close`;
  return (
    <Sidebar>
      <div
        className={cx(
          CS.px4,
          CS.pt3,
          CS.flex,
          CS.justifyBetween,
          CS.alignCenter,
        )}
      >
        <Subhead>{t`Subscriptions`}</Subhead>

        <Flex align="center">
          <Tooltip label={createSubscriptionLabel}>
            <ActionIcon
              variant="subtle"
              size="sm"
              aria-label={createSubscriptionLabel}
              mr="1rem"
              onClick={createSubscription}
            >
              <Icon name="add" />
            </ActionIcon>
          </Tooltip>

          <Tooltip label={closeSidebarLabel}>
            <ActionIcon
              variant="subtle"
              size="sm"
              aria-label={closeSidebarLabel}
              onClick={onCancel}
            >
              <Icon name="close" />
            </ActionIcon>
          </Tooltip>
        </Flex>
      </div>
      <div className={cx(CS.my2, CS.mx4)}>
        {pulses.map((pulse) => {
          const shownHandler = getListedHandler(pulse.handlers);
          const editableHandler = getEditableHandler(shownHandler, formInput);
          const canEdit = editableHandler != null;

          return (
            <Card
              aria-label="Pulse Card"
              key={pulse.id}
              className={cx(S.pulseCard, { [S.pulseCardEditable]: canEdit })}
              p={0}
              radius="sm"
              shadow="none"
              withBorder
              onClick={() =>
                editableHandler != null && editPulse(pulse, editableHandler)
              }
            >
              <div
                className={cx(CS.px3, CS.py2, CS.hoverParent, CS.hoverInherit, {
                  [CS.textWhiteHover]: canEdit,
                })}
              >
                <div
                  className={cx(
                    CS.flex,
                    CS.alignCenter,
                    CS.mb1,
                    CS.hoverChild,
                    CS.hoverInherit,
                  )}
                >
                  <Icon
                    name={
                      shownHandler?.channel_type === "channel/email"
                        ? "mail"
                        : "slack"
                    }
                    className={CS.mr1}
                    size={12}
                  />
                  {shownHandler != null && (
                    <Label
                      className={cx(CS.hoverChild, CS.hoverInherit)}
                      mb="0"
                    >
                      {getDeliveryText(
                        shownHandler,
                        pulse.subscriptions[0]?.cron_schedule,
                      )}
                    </Label>
                  )}
                </div>
                <PulseDetails
                  pulse={pulse}
                  handler={shownHandler}
                  users={users}
                  parameters={parameters}
                />
              </div>
            </Card>
          );
        })}
      </div>
    </Sidebar>
  );
}

function getDeliveryText(
  handler: DashboardNotificationHandler,
  cron: string | undefined,
): string {
  const schedule = parseCronSchedule(cron);
  if (schedule == null && cron != null) {
    return formatSubscriptionCronDelivery(handler, cron);
  }
  return formatSubscriptionDelivery(handler, schedule ?? getCronSchedule(cron));
}

function getEmailSubject(
  handler: DashboardNotificationHandler | undefined,
): string {
  return handler?.channel_type === "channel/email"
    ? (handler.details?.subject ?? "")
    : "";
}

type PulseDetailsProps = {
  pulse: DashboardNotification;
  handler: DashboardNotificationHandler | undefined;
  users: User[];
  parameters: UiParameter[];
};

function PulseDetails({
  pulse,
  handler,
  users,
  parameters,
}: PulseDetailsProps) {
  const items: PulseDetailsItemProps[] = [
    { icon: "string", text: getEmailSubject(handler) },
    { icon: "group", text: buildRecipientText(handler, users) },
    {
      icon: "filter",
      text: buildFilterText(pulse.payload.parameters ?? [], parameters),
    },
  ];

  return (
    <Stack
      component="ul"
      gap="sm"
      mah={130}
      className={cx(CS.scrollX, CS.scrollY)}
    >
      {items
        .filter(({ text }) => text !== "")
        .map(({ icon, text }) => (
          <PulseDetailsItem key={icon} icon={icon} text={text} />
        ))}
    </Stack>
  );
}

type PulseDetailsItemProps = {
  icon: IconName;
  text: string;
};

function PulseDetailsItem({ icon, text }: PulseDetailsItemProps) {
  return (
    <Group component="li" gap="sm" align="flex-start" wrap="nowrap" mr="sm">
      <Icon
        name={icon}
        size={12}
        c="text-secondary"
        className={CS.hoverChild}
      />
      <Text
        component="span"
        size="sm"
        fw="bold"
        c="text-secondary"
        className={CS.hoverChild}
      >
        {text}
      </Text>
    </Group>
  );
}

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default PulsesListSidebar;
