import { useMemo, useState } from "react";
import { t } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import { MetricCardVisualization } from "metabase/common/data-studio/components/OverviewVisualization";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { getUserCanWriteSegments } from "metabase/common/data-studio/selectors";
import { getTableQuery } from "metabase/detail-view/utils";
import { useQuestionFromOptsBuilder } from "metabase/metadata-store";
import { FilterPanel } from "metabase/querying/filters/components/FilterPanel";
import { useSelector } from "metabase/redux";
import {
  ActionIcon,
  Box,
  Button,
  Center,
  Flex,
  Group,
  Icon,
  Loader,
  Menu,
  Stack,
  Tabs,
  Text,
  TextInput,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import type { Segment, SegmentId } from "metabase-types/api";

import { usePublishedTableRows } from "../../hooks/use-published-table-rows";
import type { VariantProps } from "../../pages/PublishedTablePage/PublishedTablePage";
import { ListSkeleton } from "../ListVariant/ListVariant";

import S from "./ChillVariant.module.css";
import { SaveSegmentModal } from "./SaveSegmentModal";
import { TableActions } from "./TableActions";

const SEARCH_DEBOUNCE_MS = 300;
const SKELETON_ROW_HEIGHT = 36;
const SKELETON_COLUMNS = 8;

/** The value of the segment tabs when no segment is chosen. */
const ALL_RECORDS = "all";
/** The text size of the table visualization's cells (its DataGrid). */
const TABLE_CELL_FONT_SIZE = "12.5px";

interface ChillVariantProps extends VariantProps {
  /**
   * Where the segments go: down the left side of the card, as a row of tabs
   * inside it under the search box, or as the last step of the header's
   * breadcrumbs, which opens a menu. Except at the side, Filter and Summarize
   * move up to the header.
   *
   * "breadcrumb" is the chosen design. Only there do Filter and Summarize work
   * on the page; in the other two, kept for the record, they open the query
   * builder.
   */
  segmentsAs?: "side" | "tabs" | "breadcrumb";
}

/**
 * Nothing but the table: one line of header, a search row, and the table
 * visualization edge to edge.
 */
export function ChillVariant({
  table,
  segmentsAs = "side",
}: ChillVariantProps) {
  const [searchText, setSearchText] = useState("");
  const [segmentId, setSegmentId] = useState<SegmentId | null>(null);
  // The table's query with the filters added on this page, once there are any.
  const [userFilterQuery, setUserFilterQuery] = useState<Lib.Query | null>(
    null,
  );
  const [isSavingSegment, setIsSavingSegment] = useState(false);
  const debouncedSearchText = useDebouncedValue(searchText, SEARCH_DEBOUNCE_MS);
  const canWriteSegments = useSelector((state) =>
    getUserCanWriteSegments(state, table.collection != null),
  );
  const buildQuestion = useQuestionFromOptsBuilder();
  const tableQuery = useSelector((state) => getTableQuery(state, table));
  const filterQuery = userFilterQuery ?? tableQuery;

  // What a question made from this page starts from: the filters and the
  // segment, without the search text.
  const questionQuery = useMemo(() => {
    const segment =
      filterQuery != null && segmentId != null
        ? Lib.segmentMetadata(filterQuery, segmentId)
        : null;
    return filterQuery != null && segment != null
      ? Lib.filter(filterQuery, -1, segment)
      : filterQuery;
  }, [filterQuery, segmentId]);

  const {
    dataset,
    jsQuery,
    filteredQuery,
    isFetching,
    canMatch,
    error,
    refetch,
  } = usePublishedTableRows(table, debouncedSearchText, null, {
    segmentId,
    baseQuery: userFilterQuery,
  });

  // Filters or a search that someone may want back later, as a segment.
  const hasUnsavedFilters =
    debouncedSearchText.trim().length > 0 ||
    (userFilterQuery != null && Lib.filters(userFilterQuery, -1).length > 0);
  const canSaveSegment =
    canWriteSegments && hasUnsavedFilters && filteredQuery != null;

  // The page moves from the loose filters to the segment made of them.
  const handleSegmentSave = (segment: Segment) => {
    setIsSavingSegment(false);
    setUserFilterQuery(null);
    setSearchText("");
    setSegmentId(segment.id);
  };

  // The table visualization draws a card, so the query gets one.
  const card = useMemo(
    () =>
      jsQuery ? buildQuestion({ dataset_query: jsQuery }).card() : undefined,
    [jsQuery, buildQuestion],
  );

  const segments = (table.segments ?? []).filter(
    (segment) => !segment.archived,
  );
  const isPending = isFetching || searchText !== debouncedSearchText;
  const exploreUrl = Urls.tableRowsQuery(table.db_id, table.id);
  const hasRows = canMatch && (dataset?.data?.rows.length ?? 0) > 0;
  const hasSegmentTabs = segmentsAs === "tabs";
  const hasSegmentCrumb = segmentsAs === "breadcrumb";
  const hasHeaderQueryButtons = segmentsAs !== "side";
  const segmentName =
    segments.find((segment) => segment.id === segmentId)?.name ??
    t`All records`;

  // PROTOTYPE: in the variants kept for the record, filtering and summarizing
  // happen in the query builder, so both buttons open the table there.
  const queryButtons = (
    <>
      <Button
        component={ForwardRefLink}
        to={exploreUrl}
        size="md"
        leftSection={<Icon name="filter" />}
      >
        {t`Filter`}
      </Button>
      <Button
        component={ForwardRefLink}
        to={exploreUrl}
        size="md"
        leftSection={<Icon name="sum" />}
      >
        {t`Summarize`}
      </Button>
    </>
  );

  return (
    <PageContainer data-testid="published-table-page" gap="md" px="md" pb="sm">
      <Flex align="center" justify="space-between" gap="md" pt="lg" px="sm">
        <Group gap="sm" wrap="nowrap" miw={0}>
          <Icon name="repository" c="text-secondary" />
          {table.collection != null && (
            <>
              <Text fz="xl" fw="bold" c="text-secondary" truncate>
                {table.collection.name}
              </Text>
              <Text fz="xl" c="text-secondary">
                /
              </Text>
            </>
          )}
          <Text fz="xl" fw="bold" truncate>
            {table.display_name}
          </Text>
          {hasSegmentCrumb && segments.length > 0 && (
            <>
              <Text fz="xl" c="text-secondary">
                /
              </Text>
              <Menu position="bottom-start">
                <Menu.Target>
                  <UnstyledButton
                    className={S.segmentCrumb}
                    aria-label={t`Segment`}
                    data-testid="segment-crumb"
                  >
                    <Text component="span" fz="xl" fw="bold" truncate>
                      {segmentName}
                    </Text>
                    <Icon name="chevrondown" size={12} />
                  </UnstyledButton>
                </Menu.Target>
                <Menu.Dropdown mah="20rem" style={{ overflowY: "auto" }}>
                  <Menu.Item
                    rightSection={
                      segmentId == null ? <Icon name="check" /> : null
                    }
                    onClick={() => setSegmentId(null)}
                  >
                    {t`All records`}
                  </Menu.Item>
                  {segments.map((segment) => (
                    <Menu.Item
                      key={segment.id}
                      leftSection={<Icon name="segment" />}
                      rightSection={
                        segment.id === segmentId ? <Icon name="check" /> : null
                      }
                      onClick={() => setSegmentId(segment.id)}
                    >
                      {segment.name}
                    </Menu.Item>
                  ))}
                </Menu.Dropdown>
              </Menu>
            </>
          )}
        </Group>

        <Group gap="xs" wrap="nowrap">
          {hasSegmentCrumb ? (
            filterQuery != null &&
            questionQuery != null && (
              <TableActions
                filterQuery={filterQuery}
                questionQuery={questionQuery}
                onFilterQueryChange={setUserFilterQuery}
                onRefresh={refetch}
                onSaveSegment={
                  canSaveSegment ? () => setIsSavingSegment(true) : undefined
                }
              />
            )
          ) : (
            <>
              {hasHeaderQueryButtons && queryButtons}
              <Tooltip label={t`Explore`}>
                <ActionIcon
                  component={ForwardRefLink}
                  to={exploreUrl}
                  variant="filled"
                  size="md"
                  aria-label={t`Explore`}
                  data-testid="explore-link"
                >
                  <Icon name="click" />
                </ActionIcon>
              </Tooltip>
              <Tooltip label={t`Refresh`}>
                <ActionIcon size="md" aria-label={t`Refresh`} onClick={refetch}>
                  <Icon name="refresh" />
                </ActionIcon>
              </Tooltip>
              <Tooltip label={t`Open in a new tab`}>
                <ActionIcon
                  component="a"
                  href={exploreUrl}
                  target="_blank"
                  rel="noreferrer"
                  size="md"
                  aria-label={t`Open in a new tab`}
                >
                  <Icon name="external" />
                </ActionIcon>
              </Tooltip>
            </>
          )}
        </Group>
      </Flex>

      <Flex flex={1} gap="md" mih={480}>
        {segments.length > 0 && segmentsAs === "side" && (
          <Stack
            component="nav"
            aria-label={t`Segments`}
            flex="0 0 13rem"
            gap="xs"
            pt="sm"
            style={{ overflowY: "auto" }}
            data-testid="segment-tabs"
          >
            <SegmentTab
              name={t`All records`}
              isSelected={segmentId == null}
              onSelect={() => setSegmentId(null)}
            />
            {segments.map((segment) => (
              <SegmentTab
                key={segment.id}
                name={segment.name}
                isSelected={segment.id === segmentId}
                onSelect={() => setSegmentId(segment.id)}
              />
            ))}
          </Stack>
        )}

        <Box className={S.card} flex={1} miw={0} data-testid="table-card">
          <Flex className={S.toolbar} align="center" gap="sm" px="md" py="xs">
            <TextInput
              flex={1}
              miw={0}
              value={searchText}
              onChange={(event) => setSearchText(event.target.value)}
              placeholder={t`Search this table...`}
              aria-label={t`Search rows`}
              size="md"
              classNames={{ input: S.searchInput }}
              leftSection={<Icon name="search" />}
              rightSection={isPending ? <Loader size="xs" /> : null}
            />
            {!hasHeaderQueryButtons && queryButtons}
          </Flex>

          {/* The filters added on this page, each one open to change or removal. */}
          {userFilterQuery != null && (
            <FilterPanel
              className={S.filters}
              query={userFilterQuery}
              onChange={setUserFilterQuery}
            />
          )}

          {segments.length > 0 && hasSegmentTabs && (
            <Tabs
              value={segmentId != null ? String(segmentId) : ALL_RECORDS}
              onChange={(value) =>
                setSegmentId(
                  value == null || value === ALL_RECORDS ? null : Number(value),
                )
              }
              data-testid="segment-tabs"
              styles={{
                tab: { fontSize: TABLE_CELL_FONT_SIZE },
                tabLabel: { fontSize: "inherit" },
              }}
            >
              <Tabs.List px="md" pt="sm" aria-label={t`Segments`}>
                <Tabs.Tab value={ALL_RECORDS}>{t`All records`}</Tabs.Tab>
                {segments.map((segment) => (
                  <Tabs.Tab
                    key={segment.id}
                    value={String(segment.id)}
                    leftSection={<Icon name="segment" />}
                  >
                    {segment.name}
                  </Tabs.Tab>
                ))}
              </Tabs.List>
            </Tabs>
          )}

          <Flex className={S.visualization} direction="column">
            {error != null ? (
              <Message
                title={t`We couldn't load these rows`}
                message={t`Try refreshing the table.`}
              />
            ) : isPending || (dataset == null && canMatch) ? (
              <ListSkeleton
                rowHeight={SKELETON_ROW_HEIGHT}
                columnCount={SKELETON_COLUMNS}
                withIcon={false}
              />
            ) : !hasRows || card == null ? (
              <Message
                title={t`No rows to show`}
                message={t`Try a different search, filter or segment.`}
              />
            ) : (
              <MetricCardVisualization
                card={card}
                data={dataset}
                isLoading={false}
                className={S.visualization}
              />
            )}
          </Flex>
        </Box>
      </Flex>

      {isSavingSegment && filteredQuery != null && (
        <SaveSegmentModal
          query={filteredQuery}
          onSave={handleSegmentSave}
          onClose={() => setIsSavingSegment(false)}
        />
      )}
    </PageContainer>
  );
}

interface SegmentTabProps {
  name: string;
  isSelected: boolean;
  onSelect: () => void;
}

function SegmentTab({ name, isSelected, onSelect }: SegmentTabProps) {
  return (
    <UnstyledButton
      className={S.segment}
      aria-current={isSelected ? "true" : undefined}
      onClick={onSelect}
    >
      <Icon name="segment" style={{ flexShrink: 0 }} />
      <Text component="span" inherit truncate>
        {name}
      </Text>
    </UnstyledButton>
  );
}

function Message({ title, message }: { title: string; message: string }) {
  return (
    <Center h="100%" p="xl">
      <Stack gap="xs" align="center" maw={360} ta="center">
        <Text fw="bold">{title}</Text>
        <Text c="text-secondary">{message}</Text>
      </Stack>
    </Center>
  );
}
