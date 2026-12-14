import { t } from "ttag";

import { NewItemMenu } from "metabase/nav/components/NewItemMenu";
import { Button, Icon } from "metabase/ui";
import type { CollectionId } from "metabase-types/api";

import { trackAppNewButtonClicked } from "./analytics";

type NewItemButtonProps = {
  collectionId?: CollectionId;
};

export function NewItemButton({ collectionId }: NewItemButtonProps) {
  return (
    <NewItemMenu
      trigger={
        <Button
          variant="filled"
          leftSection={<Icon name="add" size={16} />}
          aria-label={t`New`}
          onClick={() => trackAppNewButtonClicked()}
        >
          {t`New`}
        </Button>
      }
      collectionId={collectionId}
    />
  );
}
