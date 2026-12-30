import { t } from "ttag";

import {
  Description,
  Label,
} from "metabase/admin/databases/components/DatabaseFeatureComponents";
import { DatabaseInfoSection } from "metabase/admin/databases/components/DatabaseInfoSection";
import { getErrorMessage } from "metabase/api/utils/errors";
import { useToast } from "metabase/common/hooks/use-toast";
import { hasFeature } from "metabase/databases";
import type { RemoteSyncDatabaseSectionProps } from "metabase/plugins";
import { doesDatabaseSupportTransforms } from "metabase/transforms/utils";
import { Box, Flex, Switch } from "metabase/ui";

import { trackTableRemappingToggled } from "../../analytics";

const ENABLED_SETTING = "database-table-remapping-enabled";

export function TableRemappingDatabaseSection({
  database,
  settingsAvailable,
  updateDatabase,
}: RemoteSyncDatabaseSectionProps) {
  const [sendToast] = useToast();
  const isEnabled = database.settings?.[ENABLED_SETTING] ?? false;

  const isShown =
    database["can-manage"] &&
    doesDatabaseSupportTransforms(database) &&
    hasFeature(database, "schemas") &&
    settingsAvailable?.[ENABLED_SETTING]?.enabled;

  if (!isShown) {
    return null;
  }

  const handleToggle = async (enabled: boolean) => {
    try {
      await updateDatabase({
        id: database.id,
        settings: { [ENABLED_SETTING]: enabled },
      });
      trackTableRemappingToggled(enabled, database.id);
    } catch (error) {
      sendToast({
        message: getErrorMessage(error, t`Couldn't update the database`),
        variant: "negative",
      });
    }
  };

  return (
    <DatabaseInfoSection
      name={t`Transforms in worktrees`}
      description={t`In a worktree, transforms write to replacement tables in the \`mb__isolation\` schema, and queries read them. The original tables don't change.`}
      data-testid="table-remapping-database-section"
    >
      <Flex align="center" justify="space-between" mb="xxs">
        <Label htmlFor="table-remapping-toggle">
          {t`Run transforms in worktrees`}
        </Label>
        <Switch
          id="table-remapping-toggle"
          checked={isEnabled}
          onChange={(event) => handleToggle(event.currentTarget.checked)}
        />
      </Flex>
      <Box maw="22.5rem">
        <Description>
          {t`While this is off, transforms that write to this database can't run in worktrees.`}
        </Description>
      </Box>
    </DatabaseInfoSection>
  );
}
