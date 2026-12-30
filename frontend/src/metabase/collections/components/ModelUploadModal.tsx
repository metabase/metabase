import { useEffect, useMemo, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { skipToken, useListCollectionItemsQuery } from "metabase/api";
import type { OnFileUpload } from "metabase/common/collections/types";
import { UploadMode } from "metabase/redux/store/upload";
import { Button, Icon, Modal, Radio, Select, Stack, Text } from "metabase/ui";
import type { CollectionId, TableId } from "metabase-types/api";

import { findLastEditedCollectionItem } from "./utils";

export function ModelUploadModal({
  opened,
  onClose,
  onUpload,
  collectionId,
}: {
  opened: boolean;
  onClose: () => void;
  onUpload: OnFileUpload;
  collectionId: CollectionId;
}) {
  const [uploadMode, setUploadMode] = useState<UploadMode>(UploadMode.create);
  const [tableId, setTableId] = useState<TableId | null>(null);

  const { data, isLoading } = useListCollectionItemsQuery(
    opened ? { id: collectionId, models: ["card", "dataset"] } : skipToken,
  );

  const uploadableCards = useMemo(
    () => data?.data?.filter((card) => !!card.based_on_upload),
    [data],
  );
  const hasNoUploadableCards = !isLoading && uploadableCards?.length === 0;

  useEffect(
    function setDefaultTableId() {
      if (!uploadableCards?.length) {
        return;
      }

      const latestCard = findLastEditedCollectionItem(uploadableCards);
      setTableId(Number(latestCard.based_on_upload));
    },
    [uploadableCards],
  );

  const handleUpload = () => {
    if (uploadMode !== UploadMode.create && tableId) {
      const cardForTableId = uploadableCards?.find(
        (card) => card.based_on_upload === Number(tableId),
      );

      return onUpload({
        tableId: Number(tableId),
        // Unjustified type cast. FIXME
        cardId: cardForTableId?.id as number,
        uploadMode: uploadMode,
      });
    }

    return onUpload({ collectionId, uploadMode: UploadMode.create });
  };

  useEffect(() => {
    // if we trigger the modal, and there's no uploadable cards, just
    // automatically upload a new one

    if (opened && hasNoUploadableCards) {
      onUpload({ collectionId, uploadMode: UploadMode.create });
      onClose();
    }
  }, [onUpload, onClose, collectionId, opened, hasNoUploadableCards]);

  if (!uploadableCards?.length) {
    return null;
  }

  const isFormValid = uploadMode === UploadMode.create || !!tableId;

  const buttonText = (() => {
    switch (uploadMode) {
      case UploadMode.create:
        return t`Create question`;
      case UploadMode.append:
        return t`Append data`;
      case UploadMode.replace:
        return t`Replace data`;
    }
  })();

  return (
    <Modal
      density="relaxed"
      opened={opened}
      title={t`Select upload destination`}
      onClose={onClose}
    >
      <Stack gap="xl">
        <Text>
          {t`If your CSV has the same columns as a previously uploaded file, you can append data to it. Otherwise, you can create a new question.`}
        </Text>
        <Radio.Group
          value={uploadMode}
          // Unjustified type cast. FIXME
          onChange={(val) => setUploadMode(val as UploadMode)}
          pl="1px"
        >
          <Radio label={t`Create a new question`} value={UploadMode.create} />
          <Radio
            mt="lg"
            label={t`Append to a previous upload`}
            value={UploadMode.append}
          />
          <Radio
            mt="lg"
            label={t`Replace data in a previous upload`}
            value={UploadMode.replace}
          />
        </Radio.Group>
        {uploadMode !== UploadMode.create && (
          <Select
            aria-label={t`Select a previous upload`}
            leftSection={<Icon name="upload" />}
            placeholder={t`Select a previous upload`}
            value={tableId ? String(tableId) : ""}
            data={_.uniq(uploadableCards, false, (card) =>
              String(card.based_on_upload),
            ).map((card) => ({
              value: String(card.based_on_upload),
              label: card.name,
            }))}
            onChange={(value) => setTableId(value ? Number(value) : null)}
          />
        )}
      </Stack>

      <Modal.Footer>
        <Button onClick={onClose}>{t`Cancel`}</Button>
        <Button onClick={handleUpload} variant="filled" disabled={!isFormValid}>
          {buttonText}
        </Button>
      </Modal.Footer>
    </Modal>
  );
}
