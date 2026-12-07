import { useDraggable } from "@dnd-kit/core";
import cx from "classnames";
import { type ReactNode, useMemo, useState } from "react";
import { t } from "ttag";

import { useListMeasuresQuery, useSearchQuery } from "metabase/api";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { PrototypeIcon, getPrototypeIconName } from "metabase/prototype";
import {
  ActionIcon,
  Box,
  Card,
  Center,
  Ellipsified,
  Flex,
  Icon,
  Input,
  Loader,
  Text,
  TextInput,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";
import {
  type EditorSeriesStatus,
  useOpenEditorSeries,
} from "metabase/visualizer/components/VisualizationEditor/use-open-editor-series";
import { getIconForVisualizationType } from "metabase/viz-core";
import type {
  CardDisplayType,
  CardId,
  DashboardId,
  IconName,
  SearchResult,
} from "metabase-types/api";

import S from "./QuestionDrag.module.css";
import type { DraggedQuestion } from "./types";

const SEARCH_DEBOUNCE_MS = 300;

type QuestionItem = {
  cardId: CardId;
  name: string;
  display: CardDisplayType;
  icon: IconName;
  isMetric: boolean;
};

type QuestionSection = {
  key: string;
  name: string;
  items: QuestionItem[];
};

const METRICS_SECTION_KEY = "metrics";
const MEASURES_SECTION_KEY = "measures";

const byName = (a: { name: string }, b: { name: string }) =>
  a.name.localeCompare(b.name);

const toItem = (result: SearchResult): QuestionItem => ({
  cardId: Number(result.id),
  name: result.name,
  display: result.display ?? "table",
  icon: getItemIcon(result),
  isMetric: result.model === "metric",
});

function getItemIcon(result: SearchResult): IconName {
  if (result.model === "metric") {
    return "metric";
  }
  if (result.model === "dataset") {
    return "model";
  }
  return result.display
    ? getIconForVisualizationType(result.display).name
    : "table2";
}

// The questions grouped by where they are: their dashboard for a dashboard
// question, otherwise their collection.
function getSections(results: SearchResult[]): QuestionSection[] {
  const sections = new Map<string, QuestionSection>();
  for (const result of results) {
    const key = result.dashboard
      ? `dashboard:${result.dashboard.id}`
      : `collection:${result.collection?.id ?? "root"}`;
    const name =
      result.dashboard?.name ?? result.collection?.name ?? t`Our analytics`;
    const section = sections.get(key) ?? { key, name, items: [] };
    section.items.push(toItem(result));
    sections.set(key, section);
  }
  return [...sections.values()]
    .map((section) => ({
      ...section,
      items: section.items.sort(byName),
    }))
    .sort(byName);
}

/**
 * The icon of a list item: one of the new icons that are being tried out in
 * "Card builder" when there is one for it, otherwise the app's icon.
 */
function ItemIcon({ name, isNew }: { name: IconName; isNew: boolean }) {
  const prototypeName = isNew ? getPrototypeIconName(name) : null;
  return prototypeName ? (
    <PrototypeIcon className={S.itemIcon} name={prototypeName} />
  ) : (
    <Icon className={S.itemIcon} name={name} c="text-secondary" aria-hidden />
  );
}

/**
 * PROTOTYPE: the questions in the "Add questions" sidebar, in the style of the
 * field list of the Summarize sidebar. Drag a question onto the dashboard to
 * add a card, or onto a card to combine the two. A click adds a card.
 */
export function DraggableQuestionList({
  dashboardId,
  onAdd,
  onClose,
  isFlat = false,
}: {
  dashboardId: DashboardId | undefined;
  onAdd: (cardId: CardId) => void;
  onClose: () => void;
  /** In a side panel that has its own title bar: no card around the list, and no title bar */
  isFlat?: boolean;
}) {
  const [searchText, setSearchText] = useState("");
  const debouncedSearch = useDebouncedValue(searchText, SEARCH_DEBOUNCE_MS);
  const [collapsedKeys, setCollapsedKeys] = useState<ReadonlySet<string>>(
    () => new Set(),
  );
  const isSearching = searchText.trim().length > 0;

  const { data, isFetching } = useSearchQuery({
    q: debouncedSearch.trim() || undefined,
    limit: 500,
    models: ["card", "dataset", "metric"],
    include_dashboard_questions: true,
    context: "data-picker",
  });

  const results = useMemo(
    () =>
      (data?.data ?? []).filter(
        // the questions of other dashboards can't be added to this one
        (result) => !result.dashboard || result.dashboard.id === dashboardId,
      ),
    [data, dashboardId],
  );

  // In "Card builder" the metrics come first, in one section, then the
  // measures, then the questions and models by where they are
  const sections = useMemo(() => {
    if (!isFlat) {
      return getSections(results);
    }
    const metrics = results
      .filter((result) => result.model === "metric")
      .map(toItem)
      .sort(byName);
    const others = getSections(
      results.filter((result) => result.model !== "metric"),
    );
    return metrics.length > 0
      ? [
          { key: METRICS_SECTION_KEY, name: t`Metrics`, items: metrics },
          ...others,
        ]
      : others;
  }, [results, isFlat]);

  const { data: allMeasures } = useListMeasuresQuery(undefined, {
    skip: !isFlat,
  });
  const measures = useMemo(() => {
    const needle = searchText.trim().toLowerCase();
    return (allMeasures ?? [])
      .filter((measure) => measure.name.toLowerCase().includes(needle))
      .sort(byName);
  }, [allMeasures, searchText]);
  const [firstSection, ...otherSections] = sections;
  const hasMetrics = firstSection?.key === METRICS_SECTION_KEY;
  const sectionsBeforeMeasures =
    hasMetrics && firstSection ? [firstSection] : [];
  const sectionsAfterMeasures = hasMetrics ? otherSections : sections;
  const isEmpty = sections.length === 0 && measures.length === 0;

  // While a card's visualization editor is open, a click adds the question to
  // that card's chart as a series, instead of adding a card.
  const cardIds = useMemo(
    () =>
      sections.flatMap((section) => section.items.map((item) => item.cardId)),
    [sections],
  );
  const editor = useOpenEditorSeries(cardIds);
  const getItemStatus = (cardId: CardId): EditorSeriesStatus | undefined =>
    editor.isOpen ? editor.getStatus(cardId) : undefined;
  const handleItemClick = (cardId: CardId) => {
    if (!editor.isOpen) {
      onAdd(cardId);
    } else if (editor.getStatus(cardId).state === "can-add") {
      editor.addSeries(cardId);
    }
  };

  const toggleSection = (key: string) => {
    setCollapsedKeys((currentKeys) => {
      const nextKeys = new Set(currentKeys);
      if (nextKeys.has(key)) {
        nextKeys.delete(key);
      } else {
        nextKeys.add(key);
      }
      return nextKeys;
    });
  };

  const renderSection = (section: QuestionSection) => (
    <CollapsibleSection
      key={section.key}
      name={section.name}
      isExpanded={isSearching || !collapsedKeys.has(section.key)}
      onToggle={isSearching ? undefined : () => toggleSection(section.key)}
    >
      {section.items.map((item) => (
        <QuestionListItem
          key={item.cardId}
          item={item}
          searchText={searchText}
          status={getItemStatus(item.cardId)}
          hasNewIcons={isFlat}
          onClick={handleItemClick}
        />
      ))}
    </CollapsibleSection>
  );

  return (
    <Card
      className={cx(S.listCard, { [S.isFlat]: isFlat })}
      radius={isFlat ? 0 : "lg"}
      shadow={isFlat ? "none" : "xs_outline"}
      p={isFlat ? 0 : "md"}
      data-testid="draggable-question-list"
    >
      {/* the same top bar as the visualization editor's card */}
      {!isFlat && (
        <Flex className={S.listHeader}>
          <Text className={S.listTitle}>
            {/* with a card selected, a question is added to it as a series */}
            {editor.isOpen ? t`Add series` : t`Add questions`}
          </Text>
          <ActionIcon
            className={S.listClose}
            variant="subtle"
            aria-label={t`Close`}
            onClick={onClose}
          >
            <Icon name="close" />
          </ActionIcon>
        </Flex>
      )}
      <TextInput
        className={S.searchField}
        classNames={
          isFlat
            ? undefined
            : { input: S.searchInput, section: S.searchFieldSection }
        }
        variant={isFlat ? "default" : "unstyled"}
        size={isFlat ? undefined : "md"}
        placeholder={isFlat ? t`Metrics, measures, questions` : t`Search…`}
        aria-label={t`Search questions`}
        leftSection={<Icon name="search" size={isFlat ? 12 : undefined} />}
        rightSectionPointerEvents="all"
        rightSection={
          searchText.length > 0 ? (
            <Input.ClearButton
              c="text-secondary"
              aria-label={t`Clear search`}
              onClick={() => setSearchText("")}
            />
          ) : null
        }
        value={searchText}
        onChange={(event) => setSearchText(event.currentTarget.value)}
        onKeyDown={(event) => {
          if (event.key === "Escape") {
            setSearchText("");
          }
        }}
      />
      <Box className={S.listScroll}>
        {isFetching && !data ? (
          <Center className={S.listLoader}>
            <Loader size="xl" />
          </Center>
        ) : isEmpty ? (
          <Text className={S.listEmpty} c="text-secondary">
            {isSearching
              ? t`Nothing matches “${searchText.trim()}”.`
              : t`No questions yet.`}
          </Text>
        ) : (
          <>
            {sectionsBeforeMeasures.map(renderSection)}
            {measures.length > 0 && (
              <CollapsibleSection
                name={t`Measures`}
                isExpanded={
                  isSearching || !collapsedKeys.has(MEASURES_SECTION_KEY)
                }
                onToggle={
                  isSearching
                    ? undefined
                    : () => toggleSection(MEASURES_SECTION_KEY)
                }
              >
                {measures.map((measure) => (
                  <MeasureListItem
                    key={measure.id}
                    name={measure.name}
                    searchText={searchText}
                  />
                ))}
              </CollapsibleSection>
            )}
            {sectionsAfterMeasures.map(renderSection)}
          </>
        )}
      </Box>
    </Card>
  );
}

function CollapsibleSection({
  name,
  isExpanded,
  onToggle,
  children,
}: {
  name: string;
  isExpanded: boolean;
  onToggle?: () => void;
  children: ReactNode;
}) {
  return (
    <Box component="section" aria-label={name}>
      <UnstyledButton
        className={S.sectionToggle}
        aria-expanded={isExpanded}
        disabled={onToggle == null}
        onClick={onToggle}
      >
        <Icon
          className={S.sectionChevron}
          name="chevronright"
          size={12}
          aria-hidden
        />
        <span className={S.sectionName}>{name}</span>
      </UnstyledButton>
      {isExpanded && (
        <Box component="ul" className={S.items}>
          {children}
        </Box>
      )}
    </Box>
  );
}

function QuestionListItem({
  item,
  searchText,
  status,
  hasNewIcons,
  onClick,
}: {
  item: QuestionItem;
  searchText: string;
  /** If the question can be added to the chart in the open editor */
  status: EditorSeriesStatus | undefined;
  hasNewIcons: boolean;
  onClick: (cardId: CardId) => void;
}) {
  // a question that can't go into the open chart can't be picked or dragged
  const isDisabled = status != null && status.state !== "can-add";
  const data: DraggedQuestion = {
    kind: "question",
    cardId: item.cardId,
    name: item.name,
    display: item.display,
    isMetric: item.isMetric,
  };
  const { listeners, setNodeRef, isDragging } = useDraggable({
    id: `question:${item.cardId}`,
    data,
    disabled: isDisabled,
  });

  return (
    <Tooltip
      label={status?.state === "blocked" ? status.reason : undefined}
      disabled={status?.state !== "blocked"}
      position="left"
    >
      <li>
        <UnstyledButton
          ref={setNodeRef}
          className={cx(S.item, {
            [S.isDragging]: isDragging,
            [S.isDisabled]: isDisabled,
          })}
          aria-label={item.name}
          aria-disabled={isDisabled}
          {...listeners}
          onClick={() => onClick(item.cardId)}
        >
          <ItemIcon name={item.icon} isNew={hasNewIcons} />
          <MatchedLabel label={item.name} searchText={searchText} />
          <Icon name="grabber" className={S.grabber} aria-hidden />
        </UnstyledButton>
      </li>
    </Tooltip>
  );
}

/**
 * PROTOTYPE: a measure isn't a question, so it can't become a card yet. It is
 * listed, and says so.
 */
function MeasureListItem({
  name,
  searchText,
}: {
  name: string;
  searchText: string;
}) {
  return (
    <Tooltip
      label={t`Measures can't be added to a dashboard yet`}
      position="left"
    >
      <li>
        <Flex className={cx(S.item, S.isUnavailable)} aria-disabled>
          <PrototypeIcon className={S.itemIcon} name="measure" />
          <MatchedLabel label={name} searchText={searchText} />
        </Flex>
      </li>
    </Tooltip>
  );
}

// The name, with the part that matches the search in bold, as in the field
// list of the Summarize sidebar
function MatchedLabel({
  label,
  searchText,
}: {
  label: string;
  searchText: string;
}) {
  const needle = searchText.trim().toLowerCase();
  const start = needle.length > 0 ? label.toLowerCase().indexOf(needle) : -1;
  if (start < 0) {
    return <Ellipsified>{label}</Ellipsified>;
  }
  const end = start + needle.length;
  return (
    <Ellipsified tooltip={label}>
      {label.slice(0, start)}
      <strong>{label.slice(start, end)}</strong>
      {label.slice(end)}
    </Ellipsified>
  );
}
