import { t } from "ttag";

import { ActionIcon, Divider, Icon, Menu, Tooltip } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import type { QualityCheckId } from "../../types";

type QualityCheckSidesheetActionsProps = {
  isRunning: boolean;
  previousCheckId: QualityCheckId | undefined;
  nextCheckId: QualityCheckId | undefined;
  onNavigate: (checkId: QualityCheckId) => void;
  onRun: () => void;
  onCopyLink: () => void;
  onDelete: () => void;
};

export function QualityCheckSidesheetActions({
  isRunning,
  previousCheckId,
  nextCheckId,
  onNavigate,
  onRun,
  onCopyLink,
  onDelete,
}: QualityCheckSidesheetActionsProps) {
  return (
    <>
      <NavigateButton
        label={t`Previous quality check`}
        icon="chevronup"
        checkId={previousCheckId}
        onNavigate={onNavigate}
      />
      <NavigateButton
        label={t`Next quality check`}
        icon="chevrondown"
        checkId={nextCheckId}
        onNavigate={onNavigate}
      />
      <Divider orientation="vertical" />
      <Tooltip label={t`Run now`}>
        <ActionIcon
          variant="subtle"
          aria-label={t`Run now`}
          loading={isRunning}
          onClick={onRun}
        >
          <Icon name="play" />
        </ActionIcon>
      </Tooltip>
      <Menu position="bottom-end">
        <Menu.Target>
          <Tooltip label={t`More actions`}>
            <ActionIcon variant="subtle" aria-label={t`More actions`}>
              <Icon name="ellipsis" />
            </ActionIcon>
          </Tooltip>
        </Menu.Target>
        <Menu.Dropdown>
          <Menu.Item leftSection={<Icon name="link" />} onClick={onCopyLink}>
            {t`Copy link to clipboard`}
          </Menu.Item>
          <Menu.Item leftSection={<Icon name="trash" />} onClick={onDelete}>
            {t`Delete quality check`}
          </Menu.Item>
        </Menu.Dropdown>
      </Menu>
    </>
  );
}

type NavigateButtonProps = {
  label: string;
  icon: IconName;
  /** The check to open, or `undefined` at either end of the list */
  checkId: QualityCheckId | undefined;
  onNavigate: (checkId: QualityCheckId) => void;
};

function NavigateButton({
  label,
  icon,
  checkId,
  onNavigate,
}: NavigateButtonProps) {
  const isDisabled = checkId === undefined;

  const handleClick = () => {
    if (checkId !== undefined) {
      onNavigate(checkId);
    }
  };

  return (
    <Tooltip label={label} disabled={isDisabled}>
      <ActionIcon
        variant="subtle"
        aria-label={label}
        disabled={isDisabled}
        onClick={handleClick}
      >
        <Icon name={icon} />
      </ActionIcon>
    </Tooltip>
  );
}
