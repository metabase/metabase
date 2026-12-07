import { t } from "ttag";

import { EmailChannelEdit } from "metabase/notifications/channels/EmailChannelEdit";
import {
  Anchor,
  Box,
  Card,
  Group,
  Icon,
  Stack,
  Switch,
  Text,
  Title,
} from "metabase/ui";
import { getSubpathSafeUrl } from "metabase/urls";
import { useNotificationConfig } from "metabase-enterprise/security_center/advisories/hooks/use-notification-config";

export function EmailChannelCard({ isConfigured }: { isConfigured: boolean }) {
  const { config, updateEmailHandler, toggleSendToAllAdmins, users } =
    useNotificationConfig();

  if (!isConfigured) {
    return (
      <Card withBorder p="xl">
        <Group gap="sm">
          <Icon name="mail" />
          <Title order={4}>{t`Email`}</Title>
        </Group>
        <Text c="text-secondary" mt="sm">
          {t`Email is not configured.`}{" "}
          <Anchor
            href={getSubpathSafeUrl("/admin/settings/email")}
          >{t`Set up email`}</Anchor>
        </Text>
      </Card>
    );
  }

  return (
    <Card withBorder p="xl" data-testid="email-channel-card">
      <Group gap="sm" mb="xl">
        <Icon name="mail" />
        <Title order={4}>{t`Email`}</Title>
      </Group>
      <Stack gap="xl">
        <Switch
          label={t`Send to all instance admins`}
          checked={config.email.sendToAllAdmins}
          onChange={(e) => toggleSendToAllAdmins(e.currentTarget.checked)}
          data-testid="send-to-admins-toggle"
        />
        <Box>
          <Text size="sm" fw={500} mb="xxs">
            {config.email.sendToAllAdmins
              ? t`Additional recipients`
              : t`Recipients`}
          </Text>
          <EmailChannelEdit
            channel={config.email.handler}
            users={users}
            autoFocus={false}
            invalidRecipientText={(domains) =>
              t`Only addresses ending in ${domains} are allowed.`
            }
            onChange={updateEmailHandler}
          />
          {!config.email.sendToAllAdmins &&
            config.email.handler.recipients.length === 0 && (
              <Text size="sm" c="feedback-negative" mt="xxs">
                {t`At least one recipient is required.`}
              </Text>
            )}
        </Box>
      </Stack>
    </Card>
  );
}
