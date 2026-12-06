import { useState } from "react";
import { t } from "ttag";

import { Box, Text, TextInput, UnstyledButton } from "metabase/ui";

import S from "./CardSeriesEditor.module.css";

export type ListOption = { key: string; label: string };

const SEARCH_THRESHOLD = 8;

/**
 * PROTOTYPE: a plain list to pick one thing from, inside a popover. A long list gets a search
 * field on top.
 */
export function OptionList({
  options,
  selectedKey,
  emptyText,
  onPick,
}: {
  options: ListOption[];
  selectedKey?: string | null;
  emptyText?: string;
  onPick: (key: string) => void;
}) {
  const [searchText, setSearchText] = useState("");
  const normalizedText = searchText.trim().toLowerCase();
  const visibleOptions = options.filter((option) =>
    option.label.toLowerCase().includes(normalizedText),
  );

  return (
    <Box>
      {options.length > SEARCH_THRESHOLD && (
        <TextInput
          mb="xs"
          autoFocus
          aria-label={t`Search`}
          placeholder={t`Search…`}
          value={searchText}
          onChange={(event) => setSearchText(event.currentTarget.value)}
        />
      )}
      <Box className={S.OptionList} role="listbox">
        {visibleOptions.map((option) => (
          <UnstyledButton
            key={option.key}
            className={S.Option}
            role="option"
            aria-selected={option.key === selectedKey}
            onClick={() => onPick(option.key)}
          >
            {option.label}
          </UnstyledButton>
        ))}
        {visibleOptions.length === 0 && (
          <Text c="text-secondary" p="sm">
            {emptyText ?? t`Nothing found`}
          </Text>
        )}
      </Box>
    </Box>
  );
}
