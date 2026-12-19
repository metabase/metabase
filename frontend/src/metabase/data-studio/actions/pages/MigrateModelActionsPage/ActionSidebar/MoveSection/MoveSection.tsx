import { useState } from "react";
import { t } from "ttag";

import { Box, Button, Icon, Tooltip } from "metabase/ui";
import type { Card, WritebackAction } from "metabase-types/api";

import { MoveToDataActionsModal } from "./MoveToDataActionsModal";

type MoveSectionProps = {
  action: WritebackAction;
  card: Card;
  onMove: () => void;
};

export function MoveSection({ action, card, onMove }: MoveSectionProps) {
  const [opened, setOpened] = useState(false);
  const isMovable = action.type !== "implicit" || card.table_id != null;

  return (
    <>
      <Box>
        <Tooltip
          label={t`This action's model isn't based on a table, so the action can't be converted to a data action.`}
          disabled={isMovable}
        >
          <Button
            variant="filled"
            leftSection={<Icon name="bolt" />}
            disabled={!isMovable}
            onClick={() => setOpened(true)}
          >
            {t`Convert to a data action`}
          </Button>
        </Tooltip>
      </Box>
      <MoveToDataActionsModal
        action={action}
        card={card}
        opened={opened}
        onClose={() => setOpened(false)}
        onMove={onMove}
      />
    </>
  );
}
