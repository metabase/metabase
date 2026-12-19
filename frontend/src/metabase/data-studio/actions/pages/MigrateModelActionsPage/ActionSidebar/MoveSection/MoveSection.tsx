import { useState } from "react";
import { t } from "ttag";

import { Box, Button, Icon } from "metabase/ui";
import type { Card, WritebackAction } from "metabase-types/api";

import { MoveToDataActionsModal } from "./MoveToDataActionsModal";

type MoveSectionProps = {
  action: WritebackAction;
  card: Card;
  onMove: () => void;
};

export function MoveSection({ action, card, onMove }: MoveSectionProps) {
  const [opened, setOpened] = useState(false);

  return (
    <>
      <Box>
        <Button
          variant="filled"
          leftSection={<Icon name="bolt" />}
          onClick={() => setOpened(true)}
        >
          {t`Move to data actions`}
        </Button>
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
