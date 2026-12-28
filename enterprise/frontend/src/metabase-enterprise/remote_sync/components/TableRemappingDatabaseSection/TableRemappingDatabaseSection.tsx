import { t } from "ttag";
import _ from "underscore";

import {
  Description,
  Label,
} from "metabase/admin/databases/components/DatabaseFeatureComponents";
import { DatabaseInfoSection } from "metabase/admin/databases/components/DatabaseInfoSection";
import { useListSyncableDatabaseSchemasQuery } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils/errors";
import { useToast } from "metabase/common/hooks/use-toast";
import type { RemoteSyncDatabaseSectionProps } from "metabase/plugins";
import { doesDatabaseSupportTransforms } from "metabase/transforms/utils";
import { Box, Flex, Select, Switch } from "metabase/ui";
import type {
  DatabaseId,
  DatabaseSettings,
  SchemaName,
} from "metabase-types/api";

const ENABLED_SETTING = "database-transform-table-remapping-enabled";
const SCHEMA_SETTING = "database-transform-table-remapping-schema";

export function TableRemappingDatabaseSection({
  database,
  settingsAvailable,
  updateDatabase,
}: RemoteSyncDatabaseSectionProps) {
  const [sendToast] = useToast();
  const isEnabled = database.settings?.[ENABLED_SETTING] ?? false;
  const schema = database.settings?.[SCHEMA_SETTING] ?? null;

  if (
    !database["can-manage"] ||
    !doesDatabaseSupportTransforms(database) ||
    !settingsAvailable?.[ENABLED_SETTING]?.enabled
  ) {
    return null;
  }

  const handleChange = async (settings: DatabaseSettings) => {
    try {
      await updateDatabase({ id: database.id, settings });
    } catch (error) {
      sendToast({
        message: getErrorMessage(error, t`Couldn't update the database`),
        variant: "negative",
      });
    }
  };

  return (
    <DatabaseInfoSection
      name={t`Transform table remapping`}
      description={t`When you run a transform in a worktree, it writes to a replacement table, and queries in the worktree read the replacement. The original table doesn't change.`}
      data-testid="table-remapping-database-section"
    >
      <Flex align="center" justify="space-between" mb="xxs">
        <Label htmlFor="table-remapping-toggle">
          {t`Remap the target tables of transforms`}
        </Label>
        <Switch
          id="table-remapping-toggle"
          checked={isEnabled}
          onChange={(event) =>
            handleChange({ [ENABLED_SETTING]: event.currentTarget.checked })
          }
        />
      </Flex>
      <Box maw="22.5rem">
        <Description>
          {t`While this is off, transforms that write to this database can't run in worktrees. Worktrees still use the replacement tables that exist.`}
        </Description>
        {isEnabled && (
          <SchemaSelect
            databaseId={database.id}
            schema={schema}
            onChange={(schema) => handleChange({ [SCHEMA_SETTING]: schema })}
          />
        )}
      </Box>
    </DatabaseInfoSection>
  );
}

type SchemaSelectProps = {
  databaseId: DatabaseId;
  schema: SchemaName | null;
  onChange: (schema: SchemaName | null) => void;
};

function SchemaSelect({ databaseId, schema, onChange }: SchemaSelectProps) {
  const { data = [] } = useListSyncableDatabaseSchemasQuery(databaseId);

  return (
    <Select
      data={_.compact(_.uniq([schema, ...data]))}
      label={t`Schema for replacement tables`}
      placeholder={t`Select a schema`}
      description={
        !schema?.trim()
          ? t`Transforms can't run in worktrees until you select a schema.`
          : t`Existing replacement tables stay in their schema.`
      }
      mt="md"
      value={schema}
      onChange={onChange}
    />
  );
}
