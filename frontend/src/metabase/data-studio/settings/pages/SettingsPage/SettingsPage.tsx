import { t } from "ttag";

import { SetByEnvVar } from "metabase/common/components/SetByEnvVar";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useAdminSetting } from "metabase/settings";
import { Card, Center, Flex, Stack, Switch, Text, Title } from "metabase/ui";

import { useDataStudioSettings } from "../../hooks/use-data-studio-settings";
import type { DataStudioSetting } from "../../types";

import { useLocalSetting } from "./hooks";

export function SettingsPage() {
  usePageTitle(t`Settings`);
  const settings = useDataStudioSettings();

  return (
    <PageContainer gap={0}>
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs role="heading">{t`Settings`}</DataStudioBreadcrumbs>
        }
      />
      <Stack flex={1} align="center">
        {settings.length > 0 ? (
          settings.map((setting) => (
            <Setting key={setting.key} setting={setting} />
          ))
        ) : (
          <SettingsEmptyState />
        )}
      </Stack>
    </PageContainer>
  );
}

function Setting({ setting }: { setting: DataStudioSetting }) {
  const { value, handleChange, isUpdating } = useLocalSetting(
    setting.key,
    setting.value,
  );
  const { settingDetails } = useAdminSetting(setting.key);
  const envName = settingDetails?.is_env_setting
    ? settingDetails.env_name
    : undefined;

  const descriptionLines = setting.description.split("\n");

  return (
    <Card p="xxl" withBorder shadow="none" maw="40rem" w="100%">
      <Stack>
        <Flex justify="space-between" align="center">
          <Text fz="lg" lh="md" fw={700}>
            {setting.name}
          </Text>
          {typeof value === "boolean" && (
            <Switch
              checked={value}
              onChange={(e) => handleChange(e.target.checked)}
              disabled={isUpdating || envName != null}
              aria-label={setting.name}
            />
          )}
        </Flex>
        <Stack gap="sm">
          {descriptionLines.map((line, index) => (
            <Text key={index} c="text-secondary" lh="sm">
              {line}
            </Text>
          ))}
          {envName != null && <SetByEnvVar varName={envName} />}
        </Stack>
      </Stack>
    </Card>
  );
}

// DataStudioLayout gates on settings.length > 0, so a user shouldn't ever see this
// but show them something just in case they navigate directly to settings somehow
function SettingsEmptyState() {
  return (
    <Center flex={1}>
      <Stack align="center" maw="30rem" gap="lg">
        <Title order={3} ta="center">
          {t`Nothing to configure yet`}
        </Title>
        <Text ta="center" c="text-secondary">
          {t`There aren't any settings for you to change right now.`}
        </Text>
      </Stack>
    </Center>
  );
}
