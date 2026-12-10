import type { MouseEvent } from "react";
import { t } from "ttag";

import { ActionIcon, Icon, Tooltip } from "metabase/ui";

type ExpressionListButtonProps = {
  isOpen: boolean;
  onToggle: () => void;
};

export function ExpressionListButton({
  isOpen,
  onToggle,
}: ExpressionListButtonProps) {
  const label = isOpen
    ? t`Close list of expressions`
    : t`Open list of expressions`;
  return (
    <Tooltip label={label}>
      <ActionIcon
        variant="subtle"
        color="neutral"
        size="sm"
        aria-label={label}
        aria-pressed={isOpen}
        onMouseDown={keepEditorFocus}
        onClick={onToggle}
      >
        <Icon name="info" size={12} />
      </ActionIcon>
    </Tooltip>
  );
}

function keepEditorFocus(event: MouseEvent) {
  event.preventDefault();
}
