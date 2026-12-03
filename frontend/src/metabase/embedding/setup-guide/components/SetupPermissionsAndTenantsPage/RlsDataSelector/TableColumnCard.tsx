import { useDisclosure } from "@mantine/hooks";
import { useCallback } from "react";
import { t } from "ttag";

import { skipToken, useGetTableQueryMetadataQuery } from "metabase/api";
import type {
  OmniPickerItem,
  OmniPickerQuestionItem,
  OmniPickerTableItem,
} from "metabase/common/components/Pickers";
import { DataPickerModal } from "metabase/common/components/Pickers/DataPicker";
import { MiniPicker } from "metabase/common/components/Pickers/MiniPicker";
import type {
  MiniPickerItem,
  MiniPickerPickableItem,
} from "metabase/common/components/Pickers/MiniPicker/types";
import {
  Box,
  Flex,
  Icon,
  Paper,
  Select,
  Stack,
  Text,
  UnstyledButton,
} from "metabase/ui";
import type { TableId } from "metabase-types/api";

import type { TableColumnSelection } from "./RlsDataSelector";
import S from "./RlsDataSelector.module.css";

interface TableColumnCardProps {
  selection: TableColumnSelection;
  onChange: (selection: TableColumnSelection) => void;
  onRemove?: () => void;

  /** Table IDs that are already selected in other cards and should be hidden */
  selectedTableIds?: TableId[];
}

export const TableColumnCard = ({
  selection,
  onChange,
  onRemove,
  selectedTableIds = [],
}: TableColumnCardProps) => {
  const [isPickerOpen, { close: closePicker, open: openPicker }] =
    useDisclosure(false);
  const [isBrowsing, { open: openBrowse, close: closeBrowse }] =
    useDisclosure(false);

  const { currentData: tableMetadata } = useGetTableQueryMetadataQuery(
    selection.tableId != null ? { id: selection.tableId } : skipToken,
  );

  const handleTableSelect = useCallback(
    (item: MiniPickerPickableItem) => {
      if (item.model === "table" && typeof item.id === "number") {
        onChange({
          rowId: selection.rowId,
          tableId: item.id,
          columnId: null,
          tableName: null,
          columnName: null,
        });
        closePicker();
      }
    },
    [onChange, closePicker, selection.rowId],
  );

  const handleModalSelect = useCallback(
    (item: OmniPickerTableItem | OmniPickerQuestionItem) => {
      if (item.model === "table" && typeof item.id === "number") {
        onChange({
          rowId: selection.rowId,
          tableId: item.id,
          columnId: null,
          tableName: null,
          columnName: null,
        });
      }
      closeBrowse();
    },
    [onChange, closeBrowse, selection.rowId],
  );

  const handleBrowseAll = useCallback(() => {
    closePicker();
    openBrowse();
  }, [closePicker, openBrowse]);

  const handleColumnSelect = useCallback(
    (columnId: string | null) => {
      const field = tableMetadata?.fields?.find(
        (f) => String(f.id) === columnId,
      );
      onChange({
        ...selection,
        columnId: columnId ? Number(columnId) : null,
        tableName: tableMetadata?.display_name ?? null,
        columnName: field?.display_name ?? null,
      });
    },
    [selection, onChange, tableMetadata],
  );

  const columnOptions =
    tableMetadata?.fields?.map((field) => ({
      value: String(field.id),
      label: field.display_name,
    })) ?? [];

  const selectedTableName = tableMetadata?.display_name;

  const pickerValue = selection.tableId
    ? { model: "table" as const, id: selection.tableId }
    : undefined;

  const shouldHidePickerItem = useCallback(
    (pickerItem: MiniPickerItem | OmniPickerItem) => {
      const isAlreadySelected =
        pickerItem.model === "table" &&
        typeof pickerItem.id === "number" &&
        selectedTableIds.includes(pickerItem.id);
      const isOurAnalytics =
        pickerItem.model === "collection" && pickerItem.id === "root";
      const isSampleDatabase =
        pickerItem.model === "database" &&
        "is_sample" in pickerItem &&
        pickerItem.is_sample === true;

      return isAlreadySelected || isOurAnalytics || isSampleDatabase;
    },
    [selectedTableIds],
  );

  return (
    <Paper withBorder radius="sm" pos="relative" data-can-remove={!!onRemove}>
      {onRemove && (
        <UnstyledButton
          className={S.RemoveButton}
          onClick={onRemove}
          aria-label={t`Remove table`}
        >
          <Icon name="close" size={16} />
        </UnstyledButton>
      )}

      <Stack gap="xl" p="xl">
        <Box>
          <Text fw="bold" size="md" mb={4}>
            {t`Table`}
          </Text>
          <Text size="sm" c="text-secondary" mb="sm">
            {t`Will be visible to all tenant users`}
          </Text>

          <Flex
            component="button"
            type="button"
            className={S.PickerTrigger}
            onClick={openPicker}
            align="center"
            justify="space-between"
            w="100%"
            px="0.75rem"
            py="sm"
            bg="background_page-primary"
            bdrs="xxs"
          >
            <Text
              c={selectedTableName ? "text-primary" : "text-disabled"}
              size="md"
            >
              {selectedTableName ?? t`Pick a table`}
            </Text>

            <Icon name="chevrondown" size={16} />
          </Flex>

          <MiniPicker
            value={pickerValue}
            opened={isPickerOpen && !isBrowsing}
            onClose={closePicker}
            models={["table"]}
            onBrowseAll={handleBrowseAll}
            onChange={handleTableSelect}
            shouldShowLibrary={false}
            // Unjustified type cast. FIXME
            shouldHide={(item) => shouldHidePickerItem(item as MiniPickerItem)}
          />

          {isBrowsing && (
            <DataPickerModal
              title={t`Pick a table`}
              models={["table"]}
              onChange={handleModalSelect}
              onClose={closeBrowse}
              shouldDisableItem={shouldHidePickerItem}
              options={{
                hasLibrary: false,
                hasRootCollection: false,
                hasPersonalCollections: false,
              }}
            />
          )}
        </Box>

        <Box>
          <Text fw="bold" size="md" mb={4}>
            {t`Column to filter by`}
          </Text>

          <Text size="sm" c="text-secondary" mb="sm">
            {t`Tenant users will only see rows where this equals the organization_id attribute.`}
          </Text>

          <Select
            placeholder={t`Pick a column`}
            data={columnOptions}
            value={selection.columnId ? String(selection.columnId) : null}
            onChange={handleColumnSelect}
            disabled={!tableMetadata}
            comboboxProps={{ position: "bottom" }}
          />
        </Box>
      </Stack>
    </Paper>
  );
};
