import { useState } from "react";
import { t } from "ttag";

import { getIsDefaultWorktree } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { getIsTransformTableRemappingEnabled } from "metabase/transforms/selectors";
import { validateDatabase } from "metabase/transforms/utils";
import { Button, Icon, Tooltip } from "metabase/ui";
import type { Card, Database } from "metabase-types/api";

import { trackModelToTransformsMigrationModalOpened } from "../../../../analytics";
import { SourceReplacementButton } from "../../../../components/SourceReplacementButton";
import { ReplaceWithTransformModal } from "../../ReplaceWithTransformModal";

type ActionSectionProps = {
  card: Card;
  database: Database;
};

export function ActionSection({ card, database }: ActionSectionProps) {
  const [opened, setOpened] = useState(false);
  const isDefaultWorktree = useSelector(getIsDefaultWorktree);
  const isRemappingEnabled = useSelector(getIsTransformTableRemappingEnabled);
  const transformValidation = validateDatabase(database);
  const disabledReason = getDisabledReason();

  function getDisabledReason() {
    if (!isDefaultWorktree) {
      return t`Models can't be converted to transforms in a worktree.`;
    }
    if (isRemappingEnabled) {
      return t`Models can't be converted to transforms while table remapping is on.`;
    }
    return transformValidation.message;
  }

  return (
    <>
      <SourceReplacementButton>
        {({ tooltip, isDisabled }) => {
          const buttonTooltip = disabledReason ?? tooltip;
          const isButtonDisabled = isDisabled || disabledReason != null;

          return (
            <Tooltip label={buttonTooltip} disabled={!buttonTooltip}>
              <Button
                variant="filled"
                leftSection={<Icon name="transform" />}
                disabled={isButtonDisabled}
                onClick={() => {
                  trackModelToTransformsMigrationModalOpened({
                    cardId: card.id,
                  });
                  setOpened(true);
                }}
              >
                {t`Convert to a transform`}
              </Button>
            </Tooltip>
          );
        }}
      </SourceReplacementButton>
      <ReplaceWithTransformModal
        card={card}
        opened={opened}
        onClose={() => setOpened(false)}
      />
    </>
  );
}
