import type { MouseEvent } from "react";
import { t } from "ttag";

import { ActionIcon, Icon, Tooltip } from "metabase/ui";

type FormatButtonProps = {
  isDisabled: boolean;
  onFormat: () => void;
};

export function FormatButton({ isDisabled, onFormat }: FormatButtonProps) {
  const label = t`Auto-format`;
  return (
    <Tooltip label={label}>
      <ActionIcon
        variant="subtle"
        color="neutral"
        size="sm"
        aria-label={label}
        disabled={isDisabled}
        onMouseDown={keepEditorFocus}
        onClick={onFormat}
      >
        <Icon name="format_code" size={12} />
      </ActionIcon>
    </Tooltip>
  );
}

function keepEditorFocus(event: MouseEvent) {
  event.preventDefault();
}
