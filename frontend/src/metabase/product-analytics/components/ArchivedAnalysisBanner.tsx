import { t } from "ttag";

import { Api, useUpdateCardMutation } from "metabase/api";
import { listTag } from "metabase/api/tags";
import { getErrorMessage } from "metabase/api/utils";
import { ArchivedEntityBanner } from "metabase/archive/components/ArchivedEntityBanner";
import { useDeleteItem } from "metabase/archive/hooks";
import type { CollectionPickerValueItem } from "metabase/common/components/Pickers/CollectionPicker";
import { useSetCollection, useToast } from "metabase/common/hooks";
import { useDispatch } from "metabase/redux";
import { useNavigate } from "metabase/router";
import type { Card } from "metabase-types/api";

type ArchivedAnalysisBannerProps = {
  card: Card;
};

export const ArchivedAnalysisBanner = ({
  card,
}: ArchivedAnalysisBannerProps) => {
  const dispatch = useDispatch();
  const navigate = useNavigate();
  const [sendToast] = useToast();
  const [updateCard] = useUpdateCardMutation();
  const deleteItem = useDeleteItem();
  const setCollection = useSetCollection();

  const reloadBookmarks = () =>
    dispatch(Api.util.invalidateTags([listTag("bookmark")]));

  const showError = (error: unknown, fallback: string) =>
    sendToast({ message: getErrorMessage(error, fallback), icon: "warning" });

  const handleUnarchive = async () => {
    try {
      await updateCard({ id: card.id, archived: false }).unwrap();
      reloadBookmarks();
    } catch (error) {
      showError(error, t`Couldn't restore this analysis`);
    }
  };

  const handleMove = async (destination: CollectionPickerValueItem) => {
    try {
      await setCollection(
        { model: "product-analysis", id: card.id },
        {
          id: destination.id,
          type: destination.type === "trash" ? "trash" : undefined,
        },
        { message: t`Moved analysis` },
      );
      reloadBookmarks();
    } catch (error) {
      showError(error, t`Couldn't move this analysis`);
    }
  };

  const handleDeletePermanently = async () => {
    try {
      await deleteItem({ model: "product-analysis", id: card.id });
      navigate("/trash");
    } catch (error) {
      showError(error, t`There was an error permanently deleting this item.`);
    }
  };

  return (
    <ArchivedEntityBanner
      name={card.name}
      entityType={t`analysis`}
      canMove={card.can_write}
      canRestore={card.can_restore}
      canDelete={card.can_delete}
      onUnarchive={handleUnarchive}
      onMove={handleMove}
      onDeletePermanently={handleDeletePermanently}
    />
  );
};
