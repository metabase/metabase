import { useDraggable } from "@dnd-kit/core";
import cx from "classnames";
import { type ReactNode, useMemo, useState } from "react";
import { t } from "ttag";

import { useListMeasuresQuery, useSearchQuery } from "metabase/api";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import {
  PrototypeIcon,
  type PrototypeIconName,
  getPrototypeIconName,
} from "metabase/prototype";
import { useDispatch } from "metabase/redux";
import {
  Box,
  Card,
  Center,
  Ellipsified,
  Icon,
  Input,
  Loader,
  ScrollArea,
  Text,
  TextInput,
  UnstyledButton,
} from "metabase/ui";
import { getIconForVisualizationType } from "metabase/viz-core";
import type {
  CardDisplayType,
  CardId,
  DashboardId,
  IconName,
  MeasureId,
  SearchResult,
  TableId,
} from "metabase-types/api";

import { DIMENSION_ICONS } from "../CardQuerySidebar/CardDataEditor";
import { addQuestionPartToDashboard } from "../CardQuerySidebar/actions";
import type { QuestionPart } from "../CardQuerySidebar/question-parts";
import { useQuestionParts } from "../CardQuerySidebar/use-question-parts";

import S from "./QuestionDrag.module.css";
import type {
  DraggedMeasure,
  DraggedQuestion,
  DraggedQuestionPart,
} from "./types";

const SEARCH_DEBOUNCE_MS = 300;

type QuestionItem = {
  cardId: CardId;
  name: string;
  display: CardDisplayType;
  icon: IconName;
  isMetric: boolean;
  /** A saved question can be opened, to add one of its columns or aggregations */
  isExpandable: boolean;
};

type QuestionSection = {
  key: string;
  name: string;
  items: QuestionItem[];
};

const METRICS_SECTION_KEY = "metrics";
const MEASURES_SECTION_KEY = "measures";
const MODELS_SECTION_KEY = "models";

const byName = (a: { name: string }, b: { name: string }) =>
  a.name.localeCompare(b.name);

const toItem = (result: SearchResult): QuestionItem => ({
  cardId: Number(result.id),
  name: result.name,
  display: result.display ?? "table",
  icon: getItemIcon(result),
  isMetric: result.model === "metric",
  isExpandable: result.model === "card",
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
function ItemIcon({ name }: { name: IconName }) {
  const prototypeName = getPrototypeIconName(name);
  return prototypeName ? (
    <PrototypeIcon className={S.itemIcon} name={prototypeName} />
  ) : (
    <Icon className={S.itemIcon} name={name} c="text-secondary" aria-hidden />
  );
}

/**
 * PROTOTYPE: the questions in the "Add" side panel, in the style of the field
 * list of the Summarize sidebar. Drag a question or a measure onto the
 * dashboard to add a card, or onto a card to add it as a series. A click adds
 * a card.
 */
export function DraggableQuestionList({
  dashboardId,
  onAdd,
  onAddMeasure,
}: {
  dashboardId: DashboardId | undefined;
  onAdd: (cardId: CardId) => void;
  onAddMeasure: (measure: { measureId: MeasureId; tableId: TableId }) => void;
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

  // What to build from comes first: the metrics, then the measures, then the
  // models. The saved questions come last, by where they are.
  const sections = useMemo(() => {
    const ofModel = (model: string) =>
      results
        .filter((result) => result.model === model)
        .map(toItem)
        .sort(byName);
    const metrics = ofModel("metric");
    const models = ofModel("dataset");
    const questions = getSections(
      results.filter(
        (result) => result.model !== "metric" && result.model !== "dataset",
      ),
    );
    return [
      ...(metrics.length > 0
        ? [{ key: METRICS_SECTION_KEY, name: t`Metrics`, items: metrics }]
        : []),
      ...(models.length > 0
        ? [{ key: MODELS_SECTION_KEY, name: t`Models`, items: models }]
        : []),
      ...questions,
    ];
  }, [results]);

  const { data: allMeasures } = useListMeasuresQuery();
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
          onClick={onAdd}
        />
      ))}
    </CollapsibleSection>
  );

  return (
    <Card
      className={cx(S.listCard, S.isFlat)}
      radius={0}
      shadow="none"
      p={0}
      data-testid="draggable-question-list"
    >
      <TextInput
        className={S.searchField}
        placeholder={t`Metrics, measures, questions`}
        aria-label={t`Search questions`}
        leftSection={<Icon name="search" size={12} />}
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
      <ScrollArea className={S.listScroll}>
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
                    measureId={measure.id}
                    tableId={measure.table_id}
                    name={measure.name}
                    searchText={searchText}
                    onClick={() =>
                      onAddMeasure({
                        measureId: measure.id,
                        tableId: measure.table_id,
                      })
                    }
                  />
                ))}
              </CollapsibleSection>
            )}
            {sectionsAfterMeasures.map(renderSection)}
          </>
        )}
      </ScrollArea>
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
  onClick,
}: {
  item: QuestionItem;
  searchText: string;
  onClick: (cardId: CardId) => void;
}) {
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
  });
  const [isExpanded, setIsExpanded] = useState(false);

  return (
    <li>
      <Box className={S.itemRow}>
        <UnstyledButton
          ref={setNodeRef}
          className={cx(S.item, { [S.isDragging]: isDragging })}
          aria-label={item.name}
          {...listeners}
          onClick={() => onClick(item.cardId)}
        >
          <ItemIcon name={item.icon} />
          <MatchedLabel label={item.name} searchText={searchText} />
          <Icon name="grabber" className={S.grabber} aria-hidden />
        </UnstyledButton>
        {item.isExpandable && (
          <UnstyledButton
            className={S.expandButton}
            aria-label={
              isExpanded
                ? t`Hide the columns and aggregations of ${item.name}`
                : t`Show the columns and aggregations of ${item.name}`
            }
            aria-expanded={isExpanded}
            onClick={() => setIsExpanded(!isExpanded)}
          >
            <PrototypeIcon
              className={S.expandIcon}
              name="chevronright_small"
              size={12}
            />
          </UnstyledButton>
        )}
      </Box>
      {isExpanded && <QuestionPartList cardId={item.cardId} />}
    </li>
  );
}

/**
 * PROTOTYPE: what an opened question is made of: the columns it groups by, then the things it
 * measures. Each can be dragged onto the dashboard or onto a card on its own, without the rest
 * of the question. A click adds a new card.
 */
function QuestionPartList({ cardId }: { cardId: CardId }) {
  const { parts, isLoading } = useQuestionParts(cardId);

  if (isLoading) {
    return (
      <Center className={S.partsNote}>
        <Loader size="sm" />
      </Center>
    );
  }
  const items: QuestionPartItem[] = [
    ...(parts?.columns ?? []).map(
      ({ label, type }, index): QuestionPartItem => ({
        part: { kind: "column", index },
        name: label,
        icon: DIMENSION_ICONS[type].menu,
      }),
    ),
    ...(parts?.aggregations ?? []).map(
      ({ label }, index): QuestionPartItem => ({
        part: { kind: "aggregation", index },
        name: label,
        icon: "aggregation",
      }),
    ),
  ];
  if (items.length === 0) {
    return (
      <Text className={S.partsNote} c="text-secondary">
        {t`This question has no columns or aggregations to add on their own.`}
      </Text>
    );
  }

  return (
    <Box component="ul" className={cx(S.items, S.parts)}>
      {items.map((item) => (
        <QuestionPartListItem
          key={`${item.part.kind}:${item.part.index}`}
          cardId={cardId}
          item={item}
        />
      ))}
    </Box>
  );
}

type QuestionPartItem = {
  part: QuestionPart;
  name: string;
  icon: PrototypeIconName;
};

function QuestionPartListItem({
  cardId,
  item,
}: {
  cardId: CardId;
  item: QuestionPartItem;
}) {
  const dispatch = useDispatch();
  const { part, name, icon } = item;
  const data: DraggedQuestionPart = {
    kind: "question-part",
    part: part.kind,
    cardId,
    index: part.index,
    name,
    icon,
  };
  const { listeners, setNodeRef, isDragging } = useDraggable({
    id: `question-part:${cardId}:${part.kind}:${part.index}`,
    data,
  });

  return (
    <li>
      <UnstyledButton
        ref={setNodeRef}
        className={cx(S.item, { [S.isDragging]: isDragging })}
        aria-label={name}
        {...listeners}
        onClick={() => dispatch(addQuestionPartToDashboard({ cardId, part }))}
      >
        <PrototypeIcon className={S.itemIcon} name={icon} />
        <Ellipsified>{name}</Ellipsified>
        <Icon name="grabber" className={S.grabber} aria-hidden />
      </UnstyledButton>
    </li>
  );
}

/**
 * PROTOTYPE: a measure isn't a question: a click, or a drop on the dashboard,
 * adds a new card that shows it as a number. A drop on a card adds it there.
 */
function MeasureListItem({
  measureId,
  tableId,
  name,
  searchText,
  onClick,
}: {
  measureId: MeasureId;
  tableId: TableId;
  name: string;
  searchText: string;
  onClick: () => void;
}) {
  const data: DraggedMeasure = { kind: "measure", measureId, tableId, name };
  const { listeners, setNodeRef, isDragging } = useDraggable({
    id: `measure:${measureId}`,
    data,
  });

  return (
    <li>
      <UnstyledButton
        ref={setNodeRef}
        className={cx(S.item, { [S.isDragging]: isDragging })}
        aria-label={name}
        {...listeners}
        onClick={onClick}
      >
        <PrototypeIcon className={S.itemIcon} name="measure" />
        <MatchedLabel label={name} searchText={searchText} />
        <Icon name="grabber" className={S.grabber} aria-hidden />
      </UnstyledButton>
    </li>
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
