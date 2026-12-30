import { useState } from "react";
import { t } from "ttag";

import { getIsDefaultWorktree } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { validateDatabase } from "metabase/transforms/utils";
import { Button, Icon, Tooltip } from "metabase/ui";
import type { Card, Database } from "metabase-types/api";

import { trackModelToTransformsMigrationModalOpened } from "../../../../analytics";
import { SourceReplacementButton } from "../../../../components/SourceReplacementButton";
import {
  canConvertModelsToTransforms,
  getAreTransformsReadOnly,
} from "../../../../selectors";
import { ReplaceWithTransformModal } from "../../ReplaceWithTransformModal";

type ActionSectionProps = {
  card: Card;
  database: Database;
};

export function ActionSection({ card, database }: ActionSectionProps) {
  const [opened, setOpened] = useState(false);
  const isDefaultWorktree = useSelector(getIsDefaultWorktree);
  const areTransformsReadOnly = useSelector(getAreTransformsReadOnly);
  const canConvert = useSelector(canConvertModelsToTransforms);
  const transformValidation = validateDatabase(database);

  const getDisabledReason = () => {
    if (!isDefaultWorktree) {
      return t`Models can't be converted to transforms in a worktree.`;
    }
    if (!transformValidation.isValid) {
      return transformValidation.message;
    }
    if (areTransformsReadOnly || !card.can_write) {
      return t`This model can't be converted to a transform while synced content is read-only.`;
    }
  };

  return (
    <>
      <SourceReplacementButton>
        {({ tooltip, isDisabled }) => {
          const buttonTooltip = getDisabledReason() ?? tooltip;
          const isButtonDisabled =
            isDisabled ||
            !canConvert ||
            !card.can_write ||
            !transformValidation.isValid;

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
