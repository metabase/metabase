import { useState } from "react";
import { t } from "ttag";

import CS from "metabase/css/core/index.css";
import {
  findChannelId,
  getDisplayNames,
} from "metabase/notifications/channels/utils";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Autocomplete, Ellipsified } from "metabase/ui";
import type { ChannelSpec, NotificationHandlerSlack } from "metabase-types/api";

const CHANNEL_FIELD_NAME = "channel";
const CHANNEL_PREFIX = "#";
const USER_PREFIX = "@";

const ALLOWED_PREFIXES = [CHANNEL_PREFIX, USER_PREFIX];

interface SlackChannelFieldProps {
  channel: NotificationHandlerSlack;
  channelSpec: ChannelSpec;
  onChange: (newConfig: NotificationHandlerSlack) => void;
}

// TODO: this is used for new Notifications. Unify this with SlackChannelField
export const SlackChannelFieldNew = ({
  channel,
  channelSpec,
  onChange,
}: SlackChannelFieldProps) => {
  const [hasPrivateChannelWarning, setHasPrivateChannelWarning] =
    useState(false);

  const channelField = channelSpec.fields?.find(
    (field) => field.name === CHANNEL_FIELD_NAME,
  );
  const slackOptions = channelField?.options ?? [];
  const displayNames = getDisplayNames(slackOptions);
  const value = channel.recipients[0]?.details.value ?? "";

  const updateChannel = (value: string) => {
    const newChannelId = findChannelId(slackOptions, value);
    onChange({
      ...channel,
      recipients: [
        {
          type: "notification-recipient/raw-value",
          details: {
            value,
            ...(newChannelId != null && { channel_id: newChannelId }),
          },
        },
      ],
    });
  };

  const handleChange = (value: string) => {
    updateChannel(value);
    setHasPrivateChannelWarning(false);
  };

  const handleBlur = () => {
    const shouldAddPrefix =
      value.length > 0 && !ALLOWED_PREFIXES.includes(value[0]);
    const fullChannelName = shouldAddPrefix
      ? `${CHANNEL_PREFIX}${value}`
      : value;

    if (shouldAddPrefix) {
      updateChannel(fullChannelName);
    }

    const isPrivate = value.trim().length > 0 && !displayNames.includes(value);

    setHasPrivateChannelWarning(isPrivate);
  };

  const applicationName = useSelector(getApplicationName);

  return (
    <div>
      <Autocomplete
        data={displayNames}
        value={value}
        placeholder={t`Pick a user or channel...`}
        limit={300}
        // Wider than the input, so that similar long names can be told apart
        comboboxProps={{ width: "20rem", position: "bottom-start" }}
        renderOption={({ option }) => <Ellipsified>{option.value}</Ellipsified>}
        onBlur={handleBlur}
        onChange={handleChange}
      />
      {hasPrivateChannelWarning && (
        <div
          className={CS.mt1}
        >{t`In order to send subscriptions and alerts to private Slack channels, you must first add the ${applicationName} bot to them.`}</div>
      )}
    </div>
  );
};
