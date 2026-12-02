import { useState } from "react";
import { t } from "ttag";

import {
  DataPickerModal,
  type DataPickerValue,
} from "metabase/common/components/Pickers/DataPicker";
import { MiniPicker } from "metabase/common/components/Pickers/MiniPicker";
import { Box, Text, TextInput } from "metabase/ui";
import { getQuestionVirtualTableId } from "metabase-lib/v1/metadata/utils/saved-questions";
import type { TableId } from "metabase-types/api";

import S from "./CardQuerySidebar.module.css";

const MODELS: DataPickerValue["model"][] = [
  "table",
  "dataset",
  "card",
  "metric",
];

type DataSourcePickerProps = {
  /** A table's id, or a `card__` id for a model, a question or a metric. */
  onChange: (sourceId: TableId) => void;
};

/**
 * PROTOTYPE: the first step of a new card. A field that lists recent data as soon as it has focus,
 * searches as you type, and opens the full picker from "Browse all".
 */
export function DataSourcePicker({ onChange }: DataSourcePickerProps) {
  const [searchText, setSearchText] = useState("");
  const [isOpened, setIsOpened] = useState(true);
  const [isBrowsing, setIsBrowsing] = useState(false);

  return (
    <Box className={S.Section}>
      <Text className={S.Label} component="label" htmlFor="card-data-source">
        {t`Data`}
      </Text>
      <Box pos="relative">
        <TextInput
          id="card-data-source"
          placeholder={t`Search for tables, metrics and more…`}
          value={searchText}
          autoFocus
          onChange={(event) => setSearchText(event.currentTarget.value)}
          // the picker's menu closes on clicks outside it, the field's included
          onClickCapture={(event) => {
            event.stopPropagation();
            setIsOpened(true);
          }}
          onFocus={() => setIsOpened(true)}
        />
        <MiniPicker
          opened={isOpened && !isBrowsing}
          models={MODELS}
          searchQuery={searchText}
          menuProps={{ width: "target" }}
          onClose={() => setIsOpened(false)}
          onBrowseAll={() => setIsBrowsing(true)}
          onChange={(item) => {
            const sourceId =
              item.model === "table"
                ? item.id
                : getQuestionVirtualTableId(item.id);
            setIsOpened(false);
            onChange(sourceId);
          }}
        >
          <Box className={S.PickerAnchor} />
        </MiniPicker>
      </Box>
      {isBrowsing && (
        <DataPickerModal
          title={t`Pick the card's data`}
          value={undefined}
          models={MODELS}
          onChange={onChange}
          onClose={() => setIsBrowsing(false)}
        />
      )}
    </Box>
  );
}
