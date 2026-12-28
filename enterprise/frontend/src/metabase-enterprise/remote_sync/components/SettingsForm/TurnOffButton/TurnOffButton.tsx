import { useState } from "react";
import { t } from "ttag";

import { Button, Tooltip } from "metabase/ui";

import { TurnOffModal } from "./TurnOffModal";

type TurnOffButtonProps = {
  hasNonDefaultWorktrees: boolean;
};

export function TurnOffButton({ hasNonDefaultWorktrees }: TurnOffButtonProps) {
  const [isModalOpened, setIsModalOpened] = useState(false);

  return (
    <>
      <Tooltip
        label={t`Delete the worktrees first`}
        disabled={!hasNonDefaultWorktrees}
      >
        <Button
          flex="none"
          disabled={hasNonDefaultWorktrees}
          onClick={() => setIsModalOpened(true)}
        >
          {t`Turn off git integration`}
        </Button>
      </Tooltip>
      {isModalOpened && (
        <TurnOffModal
          onTurnOff={() => setIsModalOpened(false)}
          onClose={() => setIsModalOpened(false)}
        />
      )}
    </>
  );
}
