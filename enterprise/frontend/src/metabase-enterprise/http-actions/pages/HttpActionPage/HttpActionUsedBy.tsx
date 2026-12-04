import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { Card, Group, Icon, Stack, Text, Title } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { DataApp } from "metabase-types/api";

type HttpActionUsedByProps = {
  apps: DataApp[];
};

export function HttpActionUsedBy({ apps }: HttpActionUsedByProps) {
  return (
    <Stack gap="lg" data-testid="http-action-used-by">
      <Stack gap="xs">
        <Title order={4}>{t`Used by`}</Title>
        <Text c="text-secondary">
          {t`The data apps that list the action in their allowed actions can run it. Any app's dev preview can run it too, with an admin's API key.`}
        </Text>
      </Stack>
      {apps.length > 0 ? (
        <Card p={0} withBorder>
          <Stack component="ul" gap={0}>
            {apps.map((app) => (
              <Group key={app.id} component="li" gap="sm" px="lg" py="md">
                <Icon name="app" c="core-brand" />
                <Link to={Urls.dataStudioDataApp(app.slug)}>{app.name}</Link>
              </Group>
            ))}
          </Stack>
        </Card>
      ) : (
        <Card withBorder>
          <ListEmptyState label={t`No data apps list this action`} />
        </Card>
      )}
    </Stack>
  );
}
