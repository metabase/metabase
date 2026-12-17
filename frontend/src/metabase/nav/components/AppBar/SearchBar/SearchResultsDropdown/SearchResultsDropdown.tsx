import cx from "classnames";
import { jt, t } from "ttag";

import { Group, Icon, Paper, Text, rem } from "metabase/ui";
import type { SearchResult } from "metabase-types/api";

import { APP_BAR_HEIGHT } from "../../../../constants";
import { SearchResults } from "../../../SearchResults";

import S from "./SearchResultsDropdown.module.css";

const MIN_RESULTS_FOR_FOOTER_TEXT = 4;

type SearchResultsDropdownProps = {
  searchText: string;
  onSearchItemSelect: (item: SearchResult) => void;
  onFooterSelect: () => void;
};

export function SearchResultsDropdown({
  searchText,
  onSearchItemSelect,
  onFooterSelect,
}: SearchResultsDropdownProps) {
  return (
    <Paper
      display="flex"
      h={{ base: `calc(100vh - ${APP_BAR_HEIGHT})`, sm: "auto" }}
      mah={{ sm: rem(400) }}
      withBorder
      style={{ flexDirection: "column" }}
      data-testid="search-bar-results-container"
    >
      <SearchResults
        searchText={searchText.trim()}
        context="search-bar"
        renderFooter={({ total, isTotalCapped, isSelected }) => (
          <SearchResultsDropdownFooter
            total={total}
            isTotalCapped={isTotalCapped}
            isSelected={isSelected}
            onClick={onFooterSelect}
          />
        )}
        onEntitySelect={onSearchItemSelect}
        onFooterSelect={onFooterSelect}
      />
    </Paper>
  );
}

type SearchResultsDropdownFooterProps = {
  total: number;
  isTotalCapped: boolean;
  isSelected: boolean;
  onClick: () => void;
};

function SearchResultsDropdownFooter({
  total,
  isTotalCapped,
  isSelected,
  onClick,
}: SearchResultsDropdownFooterProps) {
  return (
    <Group
      className={cx(S.footer, { [S.selected]: isSelected })}
      role="button"
      data-testid="search-dropdown-footer"
      justify="space-between"
      align="center"
      px="xl"
      py={rem(10)}
      onClick={onClick}
    >
      <Text fw={700} size="sm" c="inherit">
        {!isTotalCapped && total > MIN_RESULTS_FOR_FOOTER_TEXT
          ? jt`View and filter all ${total} results`
          : t`View and filter results`}
      </Text>
      <Icon name="arrow_right" size={14} />
    </Group>
  );
}
