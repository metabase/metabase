import { useState } from "react";
import { jt, t } from "ttag";

import {
  usePersistDatabaseMutation,
  useUnpersistDatabaseMutation,
} from "metabase/api";
import { findErrorMessage } from "metabase/api/utils/errors";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { useDocsUrl } from "metabase/common/hooks";
import { hasFeature } from "metabase/databases";
import { PLUGIN_TRANSFORMS } from "metabase/plugins";
import { useSetting } from "metabase/settings";
import { Alert, Box, Flex, Icon, Stack, Switch } from "metabase/ui";
import { getModelCacheSchemaName } from "metabase-lib/v1/metadata/utils/models";
import type { Database } from "metabase-types/api";

import { Description, Error, Label } from "../../DatabaseFeatureComponents";

interface Props {
  database: Database;
  disabled: boolean;
}

export function ModelCachingControl({ database, disabled }: Props) {
  const [error, setError] = useState<string | null>(null);

  const databaseId = database.id;
  const isEnabled = hasFeature(database, "persist-models-enabled");

  const siteUUID = useSetting("site-uuid");
  const cacheSchemaName = getModelCacheSchemaName(databaseId, siteUUID || "");

  const [persistDatabase] = usePersistDatabaseMutation();
  const [unpersistDatabase] = useUnpersistDatabaseMutation();

  const handleCachingChange = async () => {
    setError(null);
    try {
      if (isEnabled) {
        await unpersistDatabase(databaseId).unwrap();
      } else {
        await persistDatabase(databaseId).unwrap();
      }
    } catch (error) {
      const message = findErrorMessage(error);
      if (message?.startsWith("Lack permissions")) {
        setError(
          t`For models to be cached, the user should have create table permission or create schema permission in this database.`,
        );
      } else {
        setError(message ?? t`An error occurred`);
      }
      throw error;
    }
  };

  const { url: docsUrl } = useDocsUrl(
    "data-modeling/models/model-persistence",
    {
      utm: {
        utm_campaign: "model_persistence",
        utm_content: "database_settings",
      },
    },
  );

  return (
    <div>
      <Flex align="center" justify="space-between" mb="xxs">
        <Label htmlFor="model-persistence-toggle">{t`Model persistence`}</Label>
        <Box>
          <Switch
            id="model-persistence-toggle"
            checked={isEnabled}
            onChange={handleCachingChange}
            disabled={disabled}
          />
        </Box>
      </Flex>
      <Box maw="22.5rem">
        {error ? <Error>{error}</Error> : null}
        <Description>
          {jt`We'll create tables with model data and refresh them on a schedule you define. To enable model persistence, you need to grant this connection's credentials read and write permissions on the "${cacheSchemaName}" schema or grant create schema permissions. ${(
            <ExternalLink
              key="model-caching-link"
              href={docsUrl}
            >{t`Learn more.`}</ExternalLink>
          )}`}
        </Description>
      </Box>
      <Stack gap="md">
        <PLUGIN_TRANSFORMS.ModelPersistenceAlert triggeredFrom="database_page" />
        {disabled && (
          <Alert
            size="compact"
            variant="light"
            icon={<Icon name="info" />}
            mb="lg"
          >
            {t`Model persistence can't be enabled when database routing is enabled.`}
          </Alert>
        )}
      </Stack>
    </div>
  );
}
