import { useDraggable } from "@dnd-kit/core";
import cx from "classnames";
import { Fragment, type ReactNode, useMemo, useState } from "react";
import { t } from "ttag";

import {
  useListCollectionsQuery,
  useListMeasuresQuery,
  useListTablesQuery,
  useSearchQuery,
} from "metabase/api";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { getUserId } from "metabase/current-user";
import {
  PrototypeIcon,
  type PrototypeIconName,
  getPrototypeIconName,
} from "metabase/prototype";
import { useSelector } from "metabase/redux";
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
  CollectionId,
  DashboardId,
  IconName,
  Measure,
  MeasureId,
  SearchResult,
  TableId,
} from "metabase-types/api";

import { DIMENSION_ICONS } from "../CardQuerySidebar/CardDataEditor";
import type { QuestionPart } from "../CardQuerySidebar/question-parts";
import { useQuestionParts } from "../CardQuerySidebar/use-question-parts";

import S from "./QuestionDrag.module.css";
import {
  type CollectionTree,
  type Folder,
  type FolderKey,
  ROOT_FOLDER,
  buildCollectionTree,
} from "./collection-tree";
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
  collectionId: CollectionId | null;
};

const METRICS_SECTION_KEY = "metrics";
const MEASURES_SECTION_KEY = "measures";
const QUESTIONS_SECTION_KEY = "questions";

/** What the panel shows in place of its sections: a collection of one of them, or a table's measures */
type Place =
  | {
      section: typeof METRICS_SECTION_KEY | typeof QUESTIONS_SECTION_KEY;
      folderId: number;
    }
  | { section: typeof MEASURES_SECTION_KEY; tableId: TableId };

const byName = (a: { name: string }, b: { name: string }) =>
  a.name.localeCompare(b.name);

const toItem = (result: SearchResult): QuestionItem => ({
  cardId: Number(result.id),
  name: result.name,
  display: result.display ?? "table",
  icon: getItemIcon(result),
  isMetric: result.model === "metric",
  isExpandable: result.model === "card",
  collectionId: result.collection?.id ?? null,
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

type OnAddPart = (added: { cardId: CardId; part: QuestionPart }) => void;

type MeasureTable = { tableId: TableId; name: string; measures: Measure[] };

/**
 * PROTOTYPE: the "Add" side panel's list. It has three sections: the metrics, the measures and
 * the questions. The metrics and the questions are in the collections they are saved in, and the
 * measures in their tables: a click on a collection or a table shows what is in it, with
 * breadcrumbs to go back. A search lists what matches, without the collections. Drag a question
 * or a measure onto the dashboard to add a card, or onto a card to add it as a series. A click
 * adds a card. Where there is nothing to drag onto, e.g. in a document, `isDraggable` is off.
 * Figma: "Replace the visualizer", nodes 202:23953, 202:24948, 202:24635 and 202:24388.
 */
export function DraggableQuestionList({
  dashboardId,
  isDraggable = true,
  onAdd,
  onAddMetric = onAdd,
  onAddMeasure,
  onAddPart,
}: {
  dashboardId: DashboardId | undefined;
  isDraggable?: boolean;
  onAdd: (cardId: CardId) => void;
  /** Without it, a metric is added as a question is */
  onAddMetric?: (cardId: CardId) => void;
  onAddMeasure: (measure: { measureId: MeasureId; tableId: TableId }) => void;
  onAddPart: OnAddPart;
}) {
  const [searchText, setSearchText] = useState("");
  const debouncedSearch = useDebouncedValue(searchText, SEARCH_DEBOUNCE_MS);
  const [collapsedKeys, setCollapsedKeys] = useState<ReadonlySet<string>>(
    () => new Set(),
  );
  const [place, setPlace] = useState<Place | null>(null);
  const isSearching = searchText.trim().length > 0;
  const userId = useSelector(getUserId);

  const { data, isFetching } = useSearchQuery({
    q: debouncedSearch.trim() || undefined,
    limit: 500,
    models: ["card", "dataset", "metric"],
    include_dashboard_questions: true,
    context: "data-picker",
  });
  const { data: allCollections } = useListCollectionsQuery();
  const { data: allMeasures } = useListMeasuresQuery();
  const { data: allTables } = useListTablesQuery();

  const { metrics, questions } = useMemo(() => {
    const items = (data?.data ?? [])
      // the questions of other dashboards can't be added to this one
      .filter(
        (result) => !result.dashboard || result.dashboard.id === dashboardId,
      )
      .map(toItem);
    return {
      metrics: items.filter((item) => item.isMetric),
      // the models are with the questions, in the collections they are saved in
      questions: items.filter((item) => !item.isMetric),
    };
  }, [data, dashboardId]);

  const { metricTree, questionTree } = useMemo(() => {
    const collections = (allCollections ?? []).map((collection) =>
      userId != null && collection.personal_owner_id === userId
        ? { ...collection, name: t`My personal collection` }
        : collection,
    );
    const getCollectionId = (item: QuestionItem) => item.collectionId;
    return {
      metricTree: buildCollectionTree({
        items: metrics,
        collections,
        getCollectionId,
        // the library's "Metrics" collection is this section
        liftedType: "library-metrics",
      }),
      questionTree: buildCollectionTree({
        items: questions,
        collections,
        getCollectionId,
      }),
    };
  }, [metrics, questions, allCollections, userId]);

  const measures = useMemo(() => {
    const needle = searchText.trim().toLowerCase();
    return (allMeasures ?? [])
      .filter(
        (measure) =>
          !measure.archived && measure.name.toLowerCase().includes(needle),
      )
      .sort(byName);
  }, [allMeasures, searchText]);

  const measureTables = useMemo(() => {
    const tables = new Map<TableId, MeasureTable>();
    measures.forEach((measure) => {
      const tableId = measure.table_id;
      const table = tables.get(tableId) ?? {
        tableId,
        name:
          allTables?.find((table) => table.id === tableId)?.display_name ??
          t`Unknown table`,
        measures: [],
      };
      table.measures.push(measure);
      tables.set(tableId, table);
    });
    return [...tables.values()].sort(byName);
  }, [measures, allTables]);

  const isEmpty =
    metrics.length === 0 && questions.length === 0 && measures.length === 0;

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

  const getSectionProps = (key: string) => ({
    isExpanded: isSearching || !collapsedKeys.has(key),
    onToggle: isSearching ? undefined : () => toggleSection(key),
  });

  const renderQuestions = (items: QuestionItem[]) =>
    items.length > 0 && (
      <Box component="ul" className={S.items}>
        {items.map((item) => (
          <QuestionListItem
            key={item.cardId}
            item={item}
            searchText={searchText}
            onClick={item.isMetric ? onAddMetric : onAdd}
            onAddPart={onAddPart}
          />
        ))}
      </Box>
    );

  const renderMeasures = (items: Measure[]) =>
    items.length > 0 && (
      <Box component="ul" className={S.items}>
        {items.map((measure) => (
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
      </Box>
    );

  // The collections under `key`, then what is in `key` itself. A search lists everything.
  const renderTree = (
    section: typeof METRICS_SECTION_KEY | typeof QUESTIONS_SECTION_KEY,
    tree: CollectionTree<QuestionItem>,
    key: FolderKey,
  ) => {
    const folders = tree.getFolders(key);
    return (
      <>
        {folders.length > 0 && (
          <Box component="ul" className={S.items}>
            {folders.map((folder) => (
              <FolderListItem
                key={folder.id}
                icon="folder"
                name={folder.name}
                onClick={() => setPlace({ section, folderId: folder.id })}
              />
            ))}
          </Box>
        )}
        {renderQuestions(tree.getItems(key))}
      </>
    );
  };

  // a place whose content is gone falls back to the sections
  const getOpenFolder = () => {
    if (place == null || place.section === MEASURES_SECTION_KEY) {
      return null;
    }
    const { section, folderId } = place;
    const tree = section === METRICS_SECTION_KEY ? metricTree : questionTree;
    return tree.hasFolder(folderId)
      ? { section, folderId, tree, path: tree.getPath(folderId) }
      : null;
  };
  const openFolder = getOpenFolder();
  const openTable =
    place?.section === MEASURES_SECTION_KEY
      ? measureTables.find((table) => table.tableId === place.tableId)
      : null;

  const renderContent = () => {
    if (isSearching) {
      return (
        <>
          {metrics.length > 0 && (
            <CollapsibleSection name={t`Metrics`} isExpanded>
              {renderQuestions([...metrics].sort(byName))}
            </CollapsibleSection>
          )}
          {measures.length > 0 && (
            <CollapsibleSection name={t`Measures`} isExpanded>
              {renderMeasures(measures)}
            </CollapsibleSection>
          )}
          {questions.length > 0 && (
            <CollapsibleSection name={t`Questions`} isExpanded>
              {renderQuestions([...questions].sort(byName))}
            </CollapsibleSection>
          )}
        </>
      );
    }
    if (openFolder != null) {
      const { section, tree, folderId, path } = openFolder;
      return (
        <Box
          component="section"
          className={S.placeSection}
          aria-label={path.at(-1)?.name}
        >
          {renderTree(section, tree, folderId)}
        </Box>
      );
    }
    if (openTable != null) {
      return (
        <Box
          component="section"
          className={S.placeSection}
          aria-label={openTable.name}
        >
          {renderMeasures(openTable.measures)}
        </Box>
      );
    }
    return (
      <>
        {metrics.length > 0 && (
          <CollapsibleSection
            name={t`Metrics`}
            {...getSectionProps(METRICS_SECTION_KEY)}
          >
            {renderTree(METRICS_SECTION_KEY, metricTree, ROOT_FOLDER)}
          </CollapsibleSection>
        )}
        {measureTables.length > 0 && (
          <CollapsibleSection
            name={t`Measures`}
            {...getSectionProps(MEASURES_SECTION_KEY)}
          >
            <Box component="ul" className={S.items}>
              {measureTables.map((table) => (
                <FolderListItem
                  key={table.tableId}
                  icon="table"
                  name={table.name}
                  onClick={() =>
                    setPlace({
                      section: MEASURES_SECTION_KEY,
                      tableId: table.tableId,
                    })
                  }
                />
              ))}
            </Box>
          </CollapsibleSection>
        )}
        {questions.length > 0 && (
          <CollapsibleSection
            name={t`Questions`}
            {...getSectionProps(QUESTIONS_SECTION_KEY)}
          >
            {renderTree(QUESTIONS_SECTION_KEY, questionTree, ROOT_FOLDER)}
          </CollapsibleSection>
        )}
      </>
    );
  };

  const getCrumbs = (): Crumb[] => {
    if (isSearching) {
      return [];
    }
    if (openFolder != null) {
      const { section, path } = openFolder;
      return path.map((folder: Folder) => ({
        key: String(folder.id),
        name: folder.name,
        onClick: () => setPlace({ section, folderId: folder.id }),
      }));
    }
    return openTable == null
      ? []
      : [{ key: "table", name: openTable.name, onClick: () => {} }];
  };
  const crumbs = getCrumbs();

  return (
    <Card
      className={cx(S.listCard, S.isFlat, {
        [S.isClickOnly]: !isDraggable,
      })}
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
      {crumbs.length > 0 && (
        <PlaceBreadcrumbs crumbs={crumbs} onGoToTop={() => setPlace(null)} />
      )}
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
          renderContent()
        )}
      </ScrollArea>
    </Card>
  );
}

type Crumb = { key: string; name: string; onClick: () => void };

/**
 * PROTOTYPE: where the list is: "All", then the collections down to the one that is shown, or
 * the table whose measures are shown. A click on one of them goes back to it.
 * Figma: "Replace the visualizer", node 202:24461.
 */
function PlaceBreadcrumbs({
  crumbs,
  onGoToTop,
}: {
  crumbs: Crumb[];
  onGoToTop: () => void;
}) {
  return (
    <Box
      component="nav"
      className={S.breadcrumbs}
      aria-label={t`Breadcrumbs`}
      data-testid="add-panel-breadcrumbs"
    >
      <UnstyledButton className={S.crumb} onClick={onGoToTop}>
        {t`All`}
      </UnstyledButton>
      {crumbs.map((crumb, index) => (
        <Fragment key={crumb.key}>
          <PrototypeIcon
            className={S.crumbSeparator}
            name="chevronright_small"
            size={12}
          />
          {index === crumbs.length - 1 ? (
            <span className={S.crumbCurrent} aria-current="page">
              {crumb.name}
            </span>
          ) : (
            <UnstyledButton className={S.crumb} onClick={crumb.onClick}>
              {crumb.name}
            </UnstyledButton>
          )}
        </Fragment>
      ))}
    </Box>
  );
}

/** A collection, or a table with measures: a click shows what is in it */
function FolderListItem({
  icon,
  name,
  onClick,
}: {
  icon: PrototypeIconName;
  name: string;
  onClick: () => void;
}) {
  return (
    <li>
      <UnstyledButton
        className={cx(S.item, S.isFolder)}
        aria-label={name}
        onClick={onClick}
      >
        <PrototypeIcon className={S.itemIcon} name={icon} />
        <Ellipsified>{name}</Ellipsified>
        <PrototypeIcon
          className={S.folderChevron}
          name="chevronright_small"
          size={12}
        />
      </UnstyledButton>
    </li>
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
      {isExpanded && children}
    </Box>
  );
}

function QuestionListItem({
  item,
  searchText,
  onClick,
  onAddPart,
}: {
  item: QuestionItem;
  searchText: string;
  onClick: (cardId: CardId) => void;
  onAddPart: OnAddPart;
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
      {isExpanded && (
        <QuestionPartList cardId={item.cardId} onAddPart={onAddPart} />
      )}
    </li>
  );
}

/**
 * PROTOTYPE: what an opened question is made of: the columns it groups by, then the things it
 * measures. Each can be dragged onto the dashboard or onto a card on its own, without the rest
 * of the question. A click adds a new card.
 */
function QuestionPartList({
  cardId,
  onAddPart,
}: {
  cardId: CardId;
  onAddPart: OnAddPart;
}) {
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
          onAddPart={onAddPart}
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
  onAddPart,
}: {
  cardId: CardId;
  item: QuestionPartItem;
  onAddPart: OnAddPart;
}) {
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
        onClick={() => onAddPart({ cardId, part })}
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
