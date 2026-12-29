import { VisualState, useKBar, useMatches } from "kbar";
import { useEffect, useLayoutEffect, useMemo, useRef } from "react";
import { useKeyPressEvent } from "react-use";
import { t } from "ttag";

import NoResults from "assets/img/no_results.svg";
import { Link } from "metabase/common/components/Link";
import { useShowOtherUsersCollections } from "metabase/common/hooks/use-show-other-users-collections";
import { trackSearchClick } from "metabase/common/search/analytics";
import { queryToSearch } from "metabase/router";
import {
  Flex,
  Group,
  Icon,
  Image,
  Skeleton,
  Stack,
  type StackProps,
  Text,
  rem,
} from "metabase/ui";
import type { SearchQuery } from "metabase/utils/browser";
import type { SearchResponse } from "metabase-types/api";

import { trackPaletteResultsDisplayed } from "../analytics";
import type { PaletteActionImpl } from "../types";
import { navigateActionIndex, processResults } from "../utils";

import S from "./Palette.module.css";
import { PaletteResultItem } from "./PaletteResultItem";
import { PaletteResultList } from "./PaletteResultsList";

const PAGE_SIZE = 4;

const FullSearchCTA = ({
  locationQuery,
  searchResults,
  debouncedSearchTerm,
  onClick,
}: {
  locationQuery: SearchQuery;
  searchResults: SearchResponse;
  debouncedSearchTerm: string;
  onClick: () => void;
}) => {
  const showOtherUsersCollections = useShowOtherUsersCollections();
  if (!searchResults.total && !showOtherUsersCollections) {
    return null;
  }

  const promptSearchEverything =
    !searchResults.total && showOtherUsersCollections;

  return (
    <Text
      c="core-brand"
      component={Link}
      fw={700}
      id="search-results-metadata"
      to={{
        pathname: "search",
        search: queryToSearch({
          ...locationQuery,
          q: debouncedSearchTerm,
        }),
      }}
      className={S.viewAndFilterResults}
      onClick={onClick}
    >
      <Group align="center" gap={rem(4)}>
        <span>
          {promptSearchEverything
            ? t`Search everything`
            : searchResults.total_capped
              ? t`View and filter results`
              : t`View and filter all ${searchResults.total} results`}
        </span>
        <Icon name="chevronright" size={12} />
      </Group>
    </Text>
  );
};

type Props = Omit<StackProps, "children"> & {
  locationQuery: SearchQuery;
  searchRequestId?: string;
  searchFulfilledAt?: number;
  searchResults?: SearchResponse;
  liveSearchTerm: string;
  debouncedSearchTerm: string;
};

export const PaletteResults = ({
  locationQuery,
  searchRequestId,
  searchFulfilledAt,
  searchResults,
  liveSearchTerm,
  debouncedSearchTerm,
  ...props
}: Props) => {
  // Used for finding actions within the list
  const { query, visible } = useKBar((state) => ({
    visible: state.visualState !== VisualState.hidden,
  }));

  const { results } = useMatches();

  const processedResults = useMemo(
    () =>
      processResults(
        // Unjustified type cast. FIXME
        results as (PaletteActionImpl | string)[],
        liveSearchTerm.length !== 0,
      ),
    [results, liveSearchTerm],
  );

  // When the user last changed the input, until its results are reported.
  const startedAt = useRef<number | null>(null);
  const settledAt = useRef(0);
  const displayedRequest = useRef<string | undefined>(undefined);

  useLayoutEffect(() => {
    startedAt.current = Date.now();
  }, [liveSearchTerm, visible]);

  useLayoutEffect(() => {
    settledAt.current = Date.now();
  }, [debouncedSearchTerm]);

  useLayoutEffect(() => {
    if (
      !visible ||
      !liveSearchTerm ||
      liveSearchTerm !== debouncedSearchTerm ||
      !searchRequestId ||
      // A background refetch shows results that the user did not wait for.
      startedAt.current === null ||
      // Cached results show briefly before the request that replaces them.
      !searchFulfilledAt ||
      searchFulfilledAt < settledAt.current
    ) {
      return;
    }

    // KBar registers actions after the response arrives. Wait for the matching rows or
    // the explicit empty state, excluding local actions and the previous request's rows.
    const page = processedResults.filter(
      (item) =>
        typeof item !== "string" &&
        item.extra?.searchRequestId === searchRequestId,
    );
    if (page.length === 0) {
      return;
    }

    const waitedSince = startedAt.current;
    startedAt.current = null;
    if (displayedRequest.current === searchRequestId) {
      // The user edited the text and undid it before it settled.
      return;
    }
    displayedRequest.current = searchRequestId;

    const count = page.filter(
      (item) => typeof item !== "string" && !item.disabled,
    ).length;
    trackPaletteResultsDisplayed(
      searchRequestId,
      count,
      Date.now() - waitedSince,
    );
  }, [
    visible,
    liveSearchTerm,
    debouncedSearchTerm,
    searchRequestId,
    searchFulfilledAt,
    processedResults,
  ]);

  useEffect(() => {
    if (processedResults[0] === t`Results`) {
      query.setActiveIndex(1);
    }
  }, [processedResults, query]);

  useKeyPressEvent("End", () => {
    query.setActiveIndex(
      navigateActionIndex(processedResults, processedResults.length, -1),
    );
  });

  useKeyPressEvent("Home", () => {
    query.setActiveIndex(navigateActionIndex(processedResults, -1, 1));
  });

  useKeyPressEvent("PageDown", () => {
    query.setActiveIndex((i) =>
      navigateActionIndex(processedResults, i, PAGE_SIZE),
    );
  });

  useKeyPressEvent("PageUp", () => {
    query.setActiveIndex((i) =>
      navigateActionIndex(processedResults, i, -PAGE_SIZE),
    );
  });

  if (processedResults.length === 0 && liveSearchTerm.length === 0) {
    return <PaletteEmptyState />;
  }

  if (processedResults.length === 0 && liveSearchTerm.length > 0) {
    return <PaletteResultsSkeleton />;
  }

  return (
    <Stack {...props}>
      <PaletteResultList
        items={processedResults} // items needs to be a stable reference, otherwise the activeIndex will constantly be hijacked
        maxHeight={530}
        minHeight={liveSearchTerm.length === 0 ? 280 : 0}
        liveSearchTerm={liveSearchTerm}
        renderItem={({ item, active }) => {
          const isFirst = processedResults[0] === item;

          return (
            <Flex lh="1rem" pb="2px">
              {typeof item === "string" ? (
                <Group
                  fz="14px"
                  justify="space-between"
                  px="xl"
                  pt="lg"
                  pb="sm"
                  mt={isFirst ? undefined : "lg"}
                  w="100%"
                >
                  {item}

                  {item === t`Results` && searchResults && (
                    <FullSearchCTA
                      locationQuery={locationQuery}
                      searchResults={searchResults}
                      debouncedSearchTerm={debouncedSearchTerm}
                      onClick={() => {
                        query.setVisualState(VisualState.hidden);

                        trackSearchClick({
                          itemType: "view_more",
                          position: 0,
                          context: "command-palette",
                          searchEngine: searchResults?.engine || "unknown",
                          requestId: searchRequestId,
                          entityModel: null,
                          entityId: null,
                          searchTerm: debouncedSearchTerm,
                        });
                      }}
                    />
                  )}
                </Group>
              ) : (
                <PaletteResultItem item={item} active={active} />
              )}
            </Flex>
          );
        }}
      />
    </Stack>
  );
};

function PaletteEmptyState() {
  return (
    <Stack align="center" justify="center" py="6rem" px="2rem" gap={0}>
      <Image src={NoResults} alt="no results" w={115} h={65} />
      <Text c="text-secondary" fw={700} mt="xxl">
        {t`No recent items`}
      </Text>
      <Text c="text-secondary" size="sm" mt="xxs" ta="center">
        {t`Items you've recently viewed will appear here.`}
      </Text>
    </Stack>
  );
}

function PaletteResultsSkeleton() {
  return (
    <Stack my="3.75rem" mx="4rem">
      <Skeleton height={20} radius={4} />
      <Skeleton height={20} mt={16} radius={4} />
      <Skeleton height={20} w="80%" mt={16} radius={4} />
      <Skeleton height={20} w="80%" mt={16} radius={4} />
      <Skeleton height={20} w="60%" mt={16} radius={4} />
      <Skeleton height={20} w="60%" mt={16} radius={4} />
    </Stack>
  );
}
