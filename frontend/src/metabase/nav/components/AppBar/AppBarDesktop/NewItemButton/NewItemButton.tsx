import { t } from "ttag";

import { Button, Icon } from "metabase/ui";
import type { CollectionId } from "metabase-types/api";

import { NewItemMenu } from "../../../NewItemMenu";

import { trackAppNewButtonClicked } from "./analytics";

type NewItemButtonProps = {
  collectionId?: CollectionId;
};

export function NewItemButton({ collectionId }: NewItemButtonProps) {
  return (
    <NewItemMenu
      collectionId={collectionId}
      trigger={
        <Button
          variant="filled"
          leftSection={<Icon name="add" size={16} />}
          aria-label={t`New`}
          onClick={trackAppNewButtonClicked}
        >
          {t`New`}
        </Button>
      }
    />
  );
}
