import cx from "classnames";
import type { KeyboardEvent, MouseEvent } from "react";
import { t } from "ttag";

import {
  getFiltersFromLocation,
  isSearchPageLocation,
} from "metabase/common/search";
import { queryToSearch, useLocation, useNavigate } from "metabase/router";
import { useSetting } from "metabase/settings";
import { Box, Flex, Icon, UnstyledButton, rem } from "metabase/ui";
import { modelToUrl } from "metabase/urls";
import { isSmallScreen } from "metabase/utils/dom";
import type { SearchResult } from "metabase-types/api";

import { APP_BAR_HEIGHT } from "../../../constants";
import { RecentsList } from "../../RecentsList";

import S from "./SearchBar.module.css";
import { SearchResultsDropdown } from "./SearchResultsDropdown";
import { useSearchActivity, useSearchText } from "./hooks";

type SearchBarProps = {
  onSearchActive?: () => void;
  onSearchInactive?: () => void;
  /**
   * Override how a search result is handled. When omitted, results navigate
   * via `modelToUrl`. The main-app caller injects a callback that zooms in on
   * indexed-entity results that match the current QB page.
   */
  onSearchItemSelect?: (result: SearchResult) => void;
};

export function SearchBar({
  onSearchActive,
  onSearchInactive,
  onSearchItemSelect,
}: SearchBarProps) {
  const location = useLocation();
  const navigate = useNavigate();
  const isTypeaheadEnabled = useSetting("search-typeahead-enabled");
  const { searchText, setSearchText } = useSearchText();
  const { containerRef, inputRef, isActive, activate, deactivate } =
    useSearchActivity({
      onActive: () => onSearchActive?.(),
      onInactive: () => {
        if (isSmallScreen()) {
          setSearchText("");
        }
        onSearchInactive?.();
      },
    });
  const hasSearchText = searchText.trim().length > 0;

  const handleSearchItemSelect = (result: SearchResult) => {
    if (onSearchItemSelect) {
      onSearchItemSelect(result);
    } else {
      navigate(modelToUrl(result));
    }
  };

  const handleSearchPageOpen = () => {
    const filters = isSearchPageLocation(location)
      ? getFiltersFromLocation(location)
      : {};
    navigate({
      pathname: "/search",
      search: queryToSearch({ q: searchText.trim(), ...filters }),
    });
  };

  const handleInputKeyPress = (event: KeyboardEvent) => {
    if (
      event.key === "Enter" &&
      hasSearchText &&
      !event.nativeEvent.isComposing
    ) {
      handleSearchPageOpen();
    }
  };

  const handleCloseClick = (event: MouseEvent) => {
    event.stopPropagation();
    deactivate();
  };

  return (
    <Box
      ref={containerRef}
      w="100%"
      maw={{ sm: rem(232) }}
      pos={{ sm: "relative" }}
    >
      <Flex
        className={cx(S.container, { [S.active]: isActive })}
        align="center"
        pos="relative"
        flex="1 1 auto"
        onClick={activate}
      >
        <Icon
          name="search"
          className={cx(S.searchIcon, { [S.active]: isActive })}
        />
        <input
          ref={inputRef}
          className={cx(S.input, { [S.active]: isActive })}
          value={searchText}
          placeholder={t`Search` + "…"}
          maxLength={200}
          onChange={(event) => setSearchText(event.target.value)}
          onKeyPress={handleInputKeyPress}
        />
        {isSmallScreen() && isActive && (
          <UnstyledButton
            className={S.closeButton}
            display="flex"
            w={rem(48)}
            h="100%"
            aria-label={t`Close search`}
            onClick={handleCloseClick}
          >
            <Icon name="close" />
          </UnstyledButton>
        )}
      </Flex>
      {isActive && isTypeaheadEnabled && (
        <Box
          pos="absolute"
          left={0}
          right={0}
          top={{ base: APP_BAR_HEIGHT, sm: rem(42) }}
          c="text-primary"
          data-testid="search-results-floating-container"
        >
          {hasSearchText ? (
            <SearchResultsDropdown
              searchText={searchText}
              onSearchItemSelect={handleSearchItemSelect}
              onFooterSelect={handleSearchPageOpen}
            />
          ) : (
            <RecentsList />
          )}
        </Box>
      )}
    </Box>
  );
}
