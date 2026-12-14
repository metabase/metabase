import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import { NewDashboardModal } from "metabase/common/CreateDashboard/NewDashboardModal";
import { NewItemMenu } from "metabase/nav/components/NewItemMenu";
import { Button, Icon } from "metabase/ui";
import type { CollectionId } from "metabase-types/api";

import { trackAppNewButtonClicked } from "./analytics";

export interface NewItemButtonProps {
  collectionId?: CollectionId;
}

const NewItemButton = ({ collectionId }: NewItemButtonProps) => {
  const [isDashboardOpen, { open: openDashboard, close: closeDashboard }] =
    useDisclosure();

  return (
    <>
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
        onCreateDashboard={openDashboard}
      />
      {isDashboardOpen && (
        <NewDashboardModal
          collectionId={collectionId}
          onClose={closeDashboard}
        />
      )}
    </>
  );
};

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default NewItemButton;
