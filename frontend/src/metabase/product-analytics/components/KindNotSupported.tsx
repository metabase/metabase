import { t } from "ttag";

import { getUnsupportedDatabaseMessage } from "metabase/product-analytics-core";
import { Stack, Text, Title } from "metabase/ui";

type KindNotSupportedProps = {
  canPickTable: boolean;
};

export const KindNotSupported = ({ canPickTable }: KindNotSupportedProps) => (
  <Stack align="center" justify="center" flex={1} gap="md" ta="center">
    <Title order={4}>{getUnsupportedDatabaseMessage()}</Title>
    {canPickTable && (
      <Text c="text-secondary">{t`Pick a table from another database.`}</Text>
    )}
  </Stack>
);
