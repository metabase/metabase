import { type KeyboardEvent, useRef, useState } from "react";
import { jt, t } from "ttag";
import _ from "underscore";

import {
  Description,
  Error,
  Label,
} from "metabase/admin/databases/components/DatabaseFeatureComponents";
import { DatabaseInfoSection } from "metabase/admin/databases/components/DatabaseInfoSection";
import { useListSyncableDatabaseSchemasQuery } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils/errors";
import type { RemoteSyncDatabaseSectionProps } from "metabase/plugins";
import { doesDatabaseSupportTransforms } from "metabase/transforms/utils";
import {
  Box,
  Flex,
  Loader,
  Select,
  SelectItem,
  Switch,
  Text,
} from "metabase/ui";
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
  // `database` can stay old after a save, until the slow request for the schemas is done
  const [savedSettings, setSavedSettings] = useState<DatabaseSettings>({});
  const [isSaving, setIsSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const settings = { ...database.settings, ...savedSettings };
  const isEnabled = settings[ENABLED_SETTING] ?? false;
  const schema = settings[SCHEMA_SETTING] ?? null;

  if (
    !database["can-manage"] ||
    !doesDatabaseSupportTransforms(database) ||
    !settingsAvailable?.[ENABLED_SETTING]?.enabled
  ) {
    return null;
  }

  const handleChange = async (changes: DatabaseSettings) => {
    setError(null);
    setIsSaving(true);
    try {
      await updateDatabase({ id: database.id, settings: changes });
      setSavedSettings((saved) => ({ ...saved, ...changes }));
    } catch (error) {
      setError(getErrorMessage(error));
    } finally {
      setIsSaving(false);
    }
  };

  return (
    <DatabaseInfoSection
      name={t`Transform table remapping`}
      description={t`When you run a transform in a worktree, it writes to a replacement table, and everything in the worktree uses the replacement. The original table doesn't change.`}
      data-testid="table-remapping-database-section"
    >
      <Flex align="center" justify="space-between" mb="xxs">
        <Label htmlFor="table-remapping-toggle">
          {t`Remap the target tables of transforms`}
        </Label>
        <Switch
          id="table-remapping-toggle"
          checked={isEnabled}
          disabled={isSaving}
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
            disabled={isSaving}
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
  disabled: boolean;
  onChange: (schema: SchemaName | null) => void;
};

function SchemaSelect({
  databaseId,
  schema,
  disabled,
  onChange,
}: SchemaSelectProps) {
  const {
    data = [],
    isFetching,
    error,
  } = useListSyncableDatabaseSchemasQuery(databaseId);
  const [searchValue, setSearchValue] = useState(schema ?? "");
  // The typed and the saved schema may not exist yet. Enter picks the first
  // option, so the typed one comes first.
  const options = _.uniq([searchValue.trim(), schema ?? "", ...data]).filter(
    (option) => option !== "",
  );
  // With no name typed, the first option is a schema that nobody chose, so
  // Enter picks an option only after the arrow keys moved to it.
  const isOptionChosen = useRef(false);

  const handleSearchChange = (value: string) => {
    isOptionChosen.current = false;
    setSearchValue(value);
  };

  const handleKeyDownCapture = (event: KeyboardEvent) => {
    if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      isOptionChosen.current = true;
    }
    if (
      event.key === "Enter" &&
      searchValue.trim() === "" &&
      !isOptionChosen.current
    ) {
      event.preventDefault();
      event.stopPropagation();
    }
  };

  return (
    <Select
      data={options}
      searchable
      searchValue={searchValue}
      rightSection={
        isFetching ? (
          <Loader size="xs" data-testid="schemas-loader" />
        ) : undefined
      }
      renderOption={({ option }) => (
        <SelectItem>
          {data.includes(option.value) ? (
            option.value
          ) : (
            <Text c="inherit" lh="inherit">
              {jt`Use ${<strong key="name">{option.value}</strong>}`}
            </Text>
          )}
        </SelectItem>
      )}
      label={t`Schema for replacement tables`}
      placeholder={t`Choose a schema or type a new one`}
      description={
        schema == null
          ? t`Transforms can't run in worktrees until you choose a schema.`
          : t`The first transform run in a worktree creates the schema if it doesn't exist. Existing replacement tables stay in their schema.`
      }
      error={error ? getErrorMessage(error) : undefined}
      mt="md"
      value={schema}
      disabled={disabled}
      onChange={onChange}
      onSearchChange={handleSearchChange}
      onKeyDownCapture={handleKeyDownCapture}
    />
  );
}
