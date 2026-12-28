import { t } from "ttag";

import { Button, Icon } from "metabase/ui";

import type { RoleColumnChange } from "../../role-column-changes";

import { RoleColumnsWarning } from "./RoleColumnsWarning";

type SetupButtonProps = {
  isSetupOpen: boolean;
  disabled: boolean;
  /** Undefined while the table loads. */
  tableName: string | undefined;
  /** The changes to the event table's role columns to warn about. */
  roleColumnChanges: RoleColumnChange[];
  onToggleSetup: () => void;
  onUpdateRoleColumns: () => void;
};

/**
 * Toggles the setup panel. When the event table's role columns have changed,
 * it shows a warning, and hovering it lists the changes.
 */
export const SetupButton = ({
  isSetupOpen,
  disabled,
  tableName,
  roleColumnChanges,
  onToggleSetup,
  onUpdateRoleColumns,
}: SetupButtonProps) => {
  const warning =
    tableName !== undefined && roleColumnChanges.length > 0
      ? t`The event settings for ${tableName} have changed`
      : undefined;
  const button = (
    <Button
      variant="default"
      leftSection={<Icon name="sliders" aria-hidden />}
      rightSection={
        warning !== undefined ? (
          <Icon name="warning" c="feedback-warning" aria-label={warning} />
        ) : undefined
      }
      aria-pressed={isSetupOpen}
      disabled={disabled}
      onClick={onToggleSetup}
    >
      {t`Setup`}
    </Button>
  );
  return warning !== undefined ? (
    <RoleColumnsWarning
      title={warning}
      changes={roleColumnChanges}
      onUpdate={onUpdateRoleColumns}
    >
      {button}
    </RoleColumnsWarning>
  ) : (
    button
  );
};
