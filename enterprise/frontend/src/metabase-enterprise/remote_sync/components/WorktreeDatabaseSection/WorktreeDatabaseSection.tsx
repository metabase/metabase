import { useState } from "react";
import { t } from "ttag";

import {
  Description,
  Error,
  Label,
} from "metabase/admin/databases/components/DatabaseFeatureComponents";
import { DatabaseInfoSection } from "metabase/admin/databases/components/DatabaseInfoSection";
import { useListSyncableDatabaseSchemasQuery } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils/errors";
import { useCreatableSelect } from "metabase/common/hooks/use-creatable-select";
import type { RemoteSyncWorktreeDatabaseSectionProps } from "metabase/plugins";
import { Box, Flex, Select, Switch } from "metabase/ui";
import type {
  DatabaseId,
  DatabaseSettings,
  SchemaName,
} from "metabase-types/api";

const ENABLED_SETTING = "database-transform-remapping-enabled";
const SCHEMA_SETTING = "database-transform-remapping-schema";

export function WorktreeDatabaseSection({
  database,
  settingsAvailable,
  updateDatabase,
}: RemoteSyncWorktreeDatabaseSectionProps) {
  const isEnabled = database.settings?.[ENABLED_SETTING] ?? false;
  const schema = database.settings?.[SCHEMA_SETTING] ?? null;
  const [error, setError] = useState<string | null>(null);

  if (
    !database["can-manage"] ||
    !settingsAvailable?.[ENABLED_SETTING]?.enabled
  ) {
    return null;
  }

  const handleChange = async (settings: DatabaseSettings) => {
    setError(null);
    try {
      await updateDatabase({ id: database.id, settings });
    } catch (error) {
      setError(getErrorMessage(error));
    }
  };

  return (
    <DatabaseInfoSection
      name={t`Transforms in worktrees`}
      description={t`Let people run transforms in a worktree without changing the tables that the main branch uses.`}
      data-testid="worktree-database-section"
    >
      <Flex align="center" justify="space-between" mb="xxs">
        <Label htmlFor="transform-remapping-toggle">
          {t`Remap the target tables of transforms`}
        </Label>
        <Switch
          id="transform-remapping-toggle"
          checked={isEnabled}
          onChange={(event) =>
            handleChange({ [ENABLED_SETTING]: event.currentTarget.checked })
          }
        />
      </Flex>
      <Box maw="22.5rem">
        <Description>
          {t`When a transform runs in a worktree and its target table has no remapping, the table is remapped to a new one in the schema you choose.`}
        </Description>
        {isEnabled && (
          <SchemaSelect
            databaseId={database.id}
            schema={schema}
            onChange={(schema) => handleChange({ [SCHEMA_SETTING]: schema })}
          />
        )}
        {error && <Error>{error}</Error>}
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
  const {
    data = [],
    isFetching,
    error,
  } = useListSyncableDatabaseSchemasQuery(databaseId);
  const selectProps = useCreatableSelect({
    data,
    value: schema,
    isLoading: isFetching,
  });

  return (
    <Select
      {...selectProps}
      label={t`Schema for the new tables`}
      placeholder={t`Pick or type a schema`}
      description={
        schema == null
          ? t`No table gets a remapping until you choose a schema.`
          : undefined
      }
      error={error ? getErrorMessage(error) : undefined}
      mt="md"
      value={schema}
      onChange={onChange}
    />
  );
}
