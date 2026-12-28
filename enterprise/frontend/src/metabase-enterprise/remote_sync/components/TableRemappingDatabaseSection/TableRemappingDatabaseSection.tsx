import { useState } from "react";
import { t } from "ttag";

import {
  Description,
  Label,
} from "metabase/admin/databases/components/DatabaseFeatureComponents";
import { DatabaseInfoSection } from "metabase/admin/databases/components/DatabaseInfoSection";
import { getErrorMessage } from "metabase/api/utils/errors";
import { useToast } from "metabase/common/hooks/use-toast";
import type { RemoteSyncDatabaseSectionProps } from "metabase/plugins";
import { doesDatabaseSupportTransforms } from "metabase/transforms/utils";
import { Box, Flex, Switch, Text, TextInput } from "metabase/ui";
import type { DatabaseSettings, SchemaName } from "metabase-types/api";

import { trackTableRemappingToggled } from "../../analytics";
import {
  TABLE_REMAPPING_SCHEMA_MAX_LENGTH,
  TABLE_REMAPPING_SCHEMA_PREFIX,
} from "../../constants";

const ENABLED_SETTING = "database-transform-table-remapping-enabled";
const SCHEMA_SETTING = "database-transform-table-remapping-schema";
const MAX_SUFFIX_LENGTH =
  TABLE_REMAPPING_SCHEMA_MAX_LENGTH - TABLE_REMAPPING_SCHEMA_PREFIX.length;

function getSuffixError(suffix: string) {
  if (!/^\w*$/.test(suffix)) {
    return t`Use only letters, digits, and underscores.`;
  }
  if (suffix.length > MAX_SUFFIX_LENGTH) {
    return t`Use at most ${MAX_SUFFIX_LENGTH} characters.`;
  }
  return null;
}

export function TableRemappingDatabaseSection({
  database,
  settingsAvailable,
  updateDatabase,
}: RemoteSyncDatabaseSectionProps) {
  const [sendToast] = useToast();
  const isEnabled = database.settings?.[ENABLED_SETTING] ?? false;
  const schema =
    database.settings?.[SCHEMA_SETTING] ?? TABLE_REMAPPING_SCHEMA_PREFIX;

  const isShown =
    database["can-manage"] &&
    doesDatabaseSupportTransforms(database) &&
    settingsAvailable?.[ENABLED_SETTING]?.enabled;

  if (!isShown) {
    return null;
  }

  const handleChange = async (settings: DatabaseSettings) => {
    try {
      await updateDatabase({ id: database.id, settings });
      return true;
    } catch (error) {
      sendToast({
        message: getErrorMessage(error, t`Couldn't update the database`),
        variant: "negative",
      });
      return false;
    }
  };

  const handleToggle = async (enabled: boolean) => {
    const isSaved = await handleChange({ [ENABLED_SETTING]: enabled });
    if (isSaved) {
      trackTableRemappingToggled(enabled, database.id);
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
          onChange={(event) => handleToggle(event.currentTarget.checked)}
        />
      </Flex>
      <Box maw="22.5rem">
        <Description>
          {t`While this is off, transforms that write to this database can't run in worktrees. Worktrees still use the replacement tables that exist.`}
        </Description>
        {isEnabled && (
          <SchemaInput
            key={schema}
            schema={schema}
            onChange={(schema) => handleChange({ [SCHEMA_SETTING]: schema })}
          />
        )}
      </Box>
    </DatabaseInfoSection>
  );
}

type SchemaInputProps = {
  schema: SchemaName;
  onChange: (schema: SchemaName) => void;
};

function SchemaInput({ schema, onChange }: SchemaInputProps) {
  const savedSuffix = schema.startsWith(TABLE_REMAPPING_SCHEMA_PREFIX)
    ? schema.slice(TABLE_REMAPPING_SCHEMA_PREFIX.length)
    : "";
  const [suffix, setSuffix] = useState(savedSuffix);
  const error = getSuffixError(suffix);

  // A pasted full name already has the prefix.
  const handleChange = (value: string) => {
    setSuffix(
      value.startsWith(TABLE_REMAPPING_SCHEMA_PREFIX)
        ? value.slice(TABLE_REMAPPING_SCHEMA_PREFIX.length)
        : value,
    );
  };

  const handleBlur = () => {
    if (error == null && suffix !== savedSuffix) {
      onChange(TABLE_REMAPPING_SCHEMA_PREFIX + suffix);
    }
  };

  return (
    <TextInput
      label={t`Schema for replacement tables`}
      description={t`Existing replacement tables stay in their schema.`}
      error={error}
      leftSection={
        <Text c="text-secondary" pl="sm">
          {TABLE_REMAPPING_SCHEMA_PREFIX}
        </Text>
      }
      leftSectionWidth="8.25rem"
      leftSectionPointerEvents="none"
      mt="md"
      value={suffix}
      onChange={(event) => handleChange(event.currentTarget.value)}
      onBlur={handleBlur}
    />
  );
}
