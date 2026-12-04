import { t } from "ttag";

import {
  Api,
  useDeleteCardMutation,
  useUpdateCardMutation,
} from "metabase/api";
import { listTag } from "metabase/api/tags";
import { ArchivedEntityBanner } from "metabase/archive/components/ArchivedEntityBanner";
import type { CollectionPickerValueItem } from "metabase/common/components/Pickers/CollectionPicker";
import { useSetCollection } from "metabase/common/hooks";
import { useDispatch } from "metabase/redux";
import { addUndo } from "metabase/redux/undo";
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
  const [updateCard] = useUpdateCardMutation();
  const [deleteCard] = useDeleteCardMutation();
  const setCollection = useSetCollection();

  const handleUnarchive = async () => {
    await updateCard({ id: card.id, archived: false });
    // The bookmarks leave out a trashed card.
    dispatch(Api.util.invalidateTags([listTag("bookmark")]));
  };

  const handleMove = (destination: CollectionPickerValueItem) =>
    setCollection(
      { model: "card", id: card.id },
      destination.model === "dashboard"
        ? { model: "dashboard", id: destination.id }
        : {
            model: "collection",
            id: destination.id,
            // A move into the trash keeps the card trashed.
            type: destination.type === "trash" ? "trash" : undefined,
          },
      { message: t`Moved analysis` },
    );

  const handleDeletePermanently = async () => {
    try {
      await deleteCard(card.id).unwrap();
      navigate("/trash");
      dispatch(
        addUndo({ message: t`This item has been permanently deleted.` }),
      );
    } catch {
      dispatch(
        addUndo({
          message: t`There was an error permanently deleting this item.`,
          variant: "negative",
        }),
      );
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
