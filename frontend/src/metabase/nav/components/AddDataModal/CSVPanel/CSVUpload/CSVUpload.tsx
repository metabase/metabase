import { useDisclosure } from "@mantine/hooks";
import cx from "classnames";
import { useState } from "react";
import { c, t } from "ttag";

import { useGetDefaultCollectionId } from "metabase/common/collections/hooks";
import { CollectionName } from "metabase/common/components/CollectionName";
import {
  CollectionPickerModal,
  type OmniPickerItem,
} from "metabase/common/components/Pickers";
import { UploadInput } from "metabase/common/components/upload";
import { useDispatch } from "metabase/redux";
import { UploadMode } from "metabase/redux/store/upload";
import { MAX_UPLOAD_STRING, uploadFile } from "metabase/redux/uploads";
import { Box, Button, Center, Group, Icon, Stack, Text } from "metabase/ui";
import type { RegularCollectionId } from "metabase-types/api";

import { trackCSVFileInputSelect } from "../../analytics";
import IconCSV from "../illustrations/csv.svg?component";
import IconCSVWarning from "../illustrations/csv_warning.svg?component";

import S from "./CSVUpload.module.css";
import { useCsvFile } from "./hooks";

type CSVUploadProps = {
  onClose: () => void;
};

export function CSVUpload({ onClose }: CSVUploadProps) {
  const dispatch = useDispatch();
  const initialCollectionId = useGetDefaultCollectionId() ?? "root";
  const [collectionId, setCollectionId] = useState(initialCollectionId);
  const {
    file,
    error,
    inputRef,
    dropZoneProps,
    isDragActive,
    handleInputChange,
    handleClear,
  } = useCsvFile();

  const handleFileSelectClick = () => {
    trackCSVFileInputSelect();
    inputRef.current?.click();
  };

  const handleUploadClick = () => {
    if (!file) {
      return;
    }
    dispatch(uploadFile({ uploadMode: UploadMode.create, collectionId, file }));
    handleClear();
    onClose();
  };

  return (
    <Stack align="stretch" justify="space-between" h="100%" w="100%">
      <Center
        ta="center"
        {...dropZoneProps}
        className={cx(S.dropZone, { [S.isActive]: isDragActive })}
        data-testid="add-data-modal-csv-dropzone"
      >
        <Stack gap="sm" align="center">
          {error ? (
            <Box component={IconCSVWarning} h={50} />
          ) : (
            <Box
              component={IconCSV}
              c={file ? "core-brand" : "text-secondary-inverse"}
              h={50}
            />
          )}
          <div>
            <Text fw="bold">
              {file?.name ?? error ?? t`Drag and drop a file here`}
            </Text>
            {!file && (
              <Text c="text-secondary">
                {c("{0} is the allowed size of a file in MB")
                  .t`.csv or .tsv files, ${MAX_UPLOAD_STRING} MB max`}
              </Text>
            )}
          </div>
          <Button
            variant="transparent"
            size="compact-md"
            onClick={file ? handleClear : handleFileSelectClick}
          >
            {file ? t`Remove` : t`Select a file`}
          </Button>
        </Stack>
      </Center>
      <Group>
        <UploadCollectionButton
          collectionId={collectionId}
          onChange={setCollectionId}
        />
        <Button variant="filled" disabled={!file} onClick={handleUploadClick}>
          {t`Upload`}
        </Button>
      </Group>
      <UploadInput
        id="add-data-modal-upload-csv-input"
        ref={inputRef}
        onChange={handleInputChange}
      />
    </Stack>
  );
}

type UploadCollectionButtonProps = {
  collectionId: RegularCollectionId;
  onChange: (collectionId: RegularCollectionId) => void;
};

function UploadCollectionButton({
  collectionId,
  onChange,
}: UploadCollectionButtonProps) {
  const [isPickerOpen, { open: openPicker, close: closePicker }] =
    useDisclosure();

  const handleChange = ({ model, id }: OmniPickerItem) => {
    // The model should always be a collection since we explicitly set it in the CollectionPickerModal.
    // In case anything ever changes in the picker, we want to ignore it in this handler.
    if (model === "collection" && (typeof id === "number" || id === "root")) {
      onChange(id);
      closePicker();
    }
  };

  return (
    <>
      <Button
        aria-label={t`Select a collection`}
        flex={1}
        justify="space-between"
        leftSection={<Icon name="folder" />}
        rightSection={<Icon name="chevrondown" />}
        styles={{ label: { flex: 1 } }}
        onClick={openPicker}
      >
        <CollectionName id={collectionId} />
      </Button>
      {isPickerOpen && (
        <CollectionPickerModal
          title={t`Select a collection`}
          value={{ id: collectionId, model: "collection" }}
          options={{
            hasPersonalCollections: true,
            hasRootCollection: true,
            hasSearch: true,
            confirmButtonText: t`Select this collection`,
          }}
          entityType="dataset"
          onChange={handleChange}
          onClose={closePicker}
        />
      )}
    </>
  );
}
