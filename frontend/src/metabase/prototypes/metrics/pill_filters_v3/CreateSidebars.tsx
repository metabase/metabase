import {
  type ReactNode,
  createContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";

import {
  skipToken,
  useCreateMeasureMutation,
  useGetTableQueryMetadataQuery,
  useListDatabasesQuery,
  useListTablesQuery,
} from "metabase/api";
import {
  useHasNotebookPicker,
  useIsCreateBesideChart,
} from "metabase/common/metrics/definition-prototype";
import { useMetadataProvider } from "metabase/metadata-store";
import { MeasureAggregationPicker } from "metabase/querying/measures";
import { ClauseStep } from "metabase/querying/notebook/components/ClauseStep";
import {
  NotebookCell,
  NotebookCellItem,
} from "metabase/querying/notebook/components/NotebookCell";
import { SegmentFilterEditor } from "metabase/segments";
import {
  ActionIcon,
  Box,
  Button,
  Group,
  Icon,
  Modal,
  Select,
  Stack,
  Text,
  TextInput,
  Textarea,
} from "metabase/ui";
import * as Lib from "metabase-lib";
import type { TableId } from "metabase-types/api";
import type { IconName } from "metabase-types/api/icon";

import { MEASURE_TABLES } from "../explorer_v3/catalog";
import { newKey } from "../explorer_v3/formula";
import { rememberFilter } from "../explorer_v3/realFilters";
import type { Segment } from "../explorer_v3/segments";

import S from "./CreateSidebars.module.css";
import { SIDEBAR_WIDTH, SidebarSection } from "./EntitySidebar";
import { NotebookSection, PLAY_BUTTON_SPACE } from "./NotebookSection";
import { NotebookTablePicker } from "./NotebookTablePicker";

/** V8: New measure or New segment, as asked for from the bar. */
export type CreatePanel =
  | {
      kind: "measure";
      table: string;
      name: string;
      insert: (measureId: string) => void;
    }
  | {
      kind: "segment";
      termKey: string;
      table: string;
      /** The pill's real table, when it reads just one. */
      tableId?: TableId;
      name: string;
    };

/** V7: the one side panel: an opened measure or metric (`measure:1`), or V8's New measure / segment. */
export type SidePanel = { kind: "entity"; id: string } | CreatePanel;

/** V8: asks the page to open New measure / New segment in its side panel. */
export const CreatePanelContext = createContext<
  ((panel: SidePanel) => void) | null
>(null);

/**
 * One side panel at a time. Opening another replaces it. That, and closing
 * it, ask first if what's open has something filled in.
 */
export function useSidePanel() {
  const [panel, setPanel] = useState<SidePanel | null>(null);
  const [key, setKey] = useState(0);
  const [isDirty, setDirty] = useState(false);
  const [pending, setPending] = useState<{ next: SidePanel | null } | null>(
    null,
  );
  const show = (next: SidePanel | null) => {
    setPanel(next);
    setKey((current) => current + 1);
    setDirty(false);
    setPending(null);
  };
  const request = (next: SidePanel | null) =>
    isDirty ? setPending({ next }) : show(next);
  return {
    panel,
    key,
    isDirty,
    isDiscardAsked: pending != null,
    show,
    request,
    requestClose: () => request(null),
    setDirty,
    openEntity: (id: string) => request({ kind: "entity", id }),
    keepEditing: () => setPending(null),
    discard: () => pending && show(pending.next),
  };
}

/** Asked before a filled-in New measure / segment is closed or replaced. */
export function DiscardPanelModal({
  onCancel,
  onConfirm,
}: {
  onCancel: () => void;
  onConfirm: () => void;
}) {
  return (
    <Modal opened title="Discard your changes?" onClose={onCancel} size="md">
      <Text>What you started in the side panel won’t be saved.</Text>
      <Modal.Footer>
        <Button onClick={onCancel}>Keep editing</Button>
        <Button variant="filled" color="negative" onClick={onConfirm}>
          Discard
        </Button>
      </Modal.Footer>
    </Modal>
  );
}

const STAGE_INDEX = -1;

/** As on Data Studio's own New measure page. */
const NAME_MAX_LENGTH = 254;

/**
 * The Sample Database's tables, and a query on the picked one. It starts on
 * `initialTableId`, from any database, or else on the table with that name.
 */
function useTableQuery(initialTable: string, initialTableId?: TableId) {
  const hasNotebookPicker = useHasNotebookPicker();
  const { data: databases } = useListDatabasesQuery();
  const sample = databases?.data.find((database) => database.is_sample);
  const { data: allTables = [] } = useListTablesQuery(
    sample ? { dbId: sample.id } : skipToken,
  );
  const tables = allTables.filter((table) => table.db_id === sample?.id);
  const { data: initial } = useGetTableQueryMetadataQuery(
    initialTableId != null ? { id: initialTableId } : skipToken,
  );
  const [pickedId, setPickedId] = useState<string | null>(null);
  const table =
    tables.find((candidate) => String(candidate.id) === pickedId) ??
    (pickedId == null
      ? (initial ??
        tables.find((candidate) => candidate.display_name === initialTable))
      : undefined);
  useGetTableQueryMetadataQuery(table ? { id: table.id } : skipToken);
  const provider = useMetadataProvider(table?.db_id ?? sample?.id ?? null);
  const baseQuery = useMemo(() => {
    const metadata = table ? Lib.tableOrCardMetadata(provider, table.id) : null;
    return metadata
      ? Lib.queryFromTableOrCardMetadata(provider, metadata)
      : null;
  }, [provider, table]);
  const [edited, setEdited] = useState<{
    tableId: TableId;
    query: Lib.Query;
  } | null>(null);
  const query =
    table && edited?.tableId === table.id ? edited.query : baseQuery;
  const setQuery = (next: Lib.Query) =>
    table && setEdited({ tableId: table.id, query: next });

  const tableSelect = hasNotebookPicker ? (
    sample && (
      <NotebookTablePicker
        databaseId={sample.id}
        provider={provider}
        query={query}
        onTablePicked={(tableId) => setPickedId(String(tableId))}
      />
    )
  ) : (
    <Select
      autoFocus
      leftSection={<Icon name="table" />}
      placeholder="Pick a table"
      searchable
      data={tables.map((candidate) => ({
        value: String(candidate.id),
        label: candidate.display_name,
      }))}
      value={table ? String(table.id) : null}
      onChange={setPickedId}
    />
  );
  return {
    table,
    query,
    setQuery,
    tableSelect,
    isTablePicked: pickedId != null,
  };
}

/**
 * Moves the keyboard on as New measure is filled in: picking a table opens the
 * function picker, and picking a function focuses it, so Tab goes on from there.
 */
function useFormulaFocus({
  pickedTableId,
  hasFormula,
}: {
  /** Null until a table is picked here and its columns are loaded. */
  pickedTableId: TableId | null;
  hasFormula: boolean;
}) {
  const fieldRef = useRef<HTMLDivElement>(null);
  const hadFormula = useRef(hasFormula);
  const getButton = () =>
    fieldRef.current?.querySelector<HTMLElement>('[role="button"]');

  useEffect(() => {
    if (hadFormula.current !== hasFormula) {
      hadFormula.current = hasFormula;
      getButton()?.focus();
    }
  }, [hasFormula]);

  useEffect(() => {
    if (pickedTableId != null && !hadFormula.current) {
      const button = getButton();
      // Focused first, so closing the picker comes back to it.
      button?.focus();
      button?.click();
    }
  }, [pickedTableId]);

  return fieldRef;
}

/** The side panel's frame for making something: title, close, body, footer. */
function CreateSidebar({
  icon,
  title,
  name,
  onNameChange,
  autoFocusName = false,
  onClose,
  children,
  footer,
}: {
  icon: IconName;
  /** The placeholder until a name is typed or suggested. */
  title: string;
  name: string;
  onNameChange: (name: string) => void;
  autoFocusName?: boolean;
  onClose: () => void;
  children: ReactNode;
  footer: ReactNode;
}) {
  const isBesideChart = useIsCreateBesideChart();
  return (
    <Stack
      {...(isBesideChart
        ? { w: "100%", className: S.besideChart }
        : {
            flex: `0 0 ${SIDEBAR_WIDTH}px`,
            w: SIDEBAR_WIDTH,
            className: S.sidePanel,
          })}
      h="100%"
      gap={0}
      bg="background_page-primary"
    >
      <Group
        px="lg"
        py="md"
        gap="sm"
        wrap="nowrap"
        style={{ borderBottom: "1px solid var(--mb-color-border-neutral)" }}
      >
        <Icon
          name={icon}
          c={icon === "ruler" ? "core-summarize" : "core-filter"}
        />
        <TextInput
          autoFocus={autoFocusName}
          flex={1}
          miw={0}
          variant="unstyled"
          placeholder={title}
          maxLength={NAME_MAX_LENGTH}
          value={name}
          onChange={(event) => onNameChange(event.currentTarget.value)}
          styles={{
            input: {
              fontSize: "var(--mantine-font-size-lg)",
              fontWeight: "bold",
            },
          }}
          aria-label="Name"
        />
        <ActionIcon
          variant="subtle"
          c="text-secondary"
          onClick={onClose}
          aria-label="Close"
        >
          <Icon name="close" />
        </ActionIcon>
      </Group>
      <Box flex={1} miw={0} mih={0} style={{ overflow: "auto" }}>
        <Stack gap="xl" p="lg">
          {children}
        </Stack>
      </Box>
      <Group
        px="lg"
        py="md"
        gap="sm"
        justify="flex-end"
        style={{ borderTop: "1px solid var(--mb-color-border-neutral)" }}
      >
        {footer}
      </Group>
    </Stack>
  );
}

/** V8: New measure in the side panel, with the notebook's Summarize block. */
export function NewMeasureSidebar({
  table: initialTable,
  initialName,
  onDirtyChange,
  onClose,
  onCreated,
}: {
  table: string;
  initialName: string;
  onDirtyChange: (isDirty: boolean) => void;
  onClose: () => void;
  onCreated: (measureId: string) => void;
}) {
  const { table, query, setQuery, tableSelect, isTablePicked } =
    useTableQuery(initialTable);
  const hasNotebookPicker = useHasNotebookPicker();
  const [typedName, setTypedName] = useState<string | null>(
    initialName === "" ? null : initialName,
  );
  const [description, setDescription] = useState("");
  const [isSaving, setIsSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [createMeasure] = useCreateMeasureMutation();

  const aggregation = query ? Lib.aggregations(query, STAGE_INDEX)[0] : null;
  const autoName =
    query && aggregation
      ? Lib.displayInfo(query, STAGE_INDEX, aggregation).displayName
      : "";
  const formulaRef = useFormulaFocus({
    pickedTableId: isTablePicked && query && table ? table.id : null,
    hasFormula: aggregation != null,
  });
  const name = typedName ?? autoName;
  const canSave = aggregation != null && name.trim() !== "";
  const isDirty =
    aggregation != null ||
    description !== "" ||
    (typedName ?? "") !== initialName;
  useEffect(() => onDirtyChange(isDirty), [isDirty, onDirtyChange]);

  const handleSave = async () => {
    if (!query || !canSave) {
      return;
    }
    setIsSaving(true);
    const result = await createMeasure({
      name: name.trim(),
      definition: Lib.toJsQuery(query),
      description: description.trim() || undefined,
    });
    setIsSaving(false);
    if (result.error || !result.data) {
      setError("Couldn’t save this measure.");
      return;
    }
    MEASURE_TABLES[name.trim()] = table?.display_name ?? initialTable;
    onCreated(`measure:${result.data.id}`);
  };

  const aggregationPicker = (
    <Box ref={formulaRef}>
      {query ? (
        <MeasureAggregationPicker query={query} onChange={setQuery} />
      ) : (
        <ClauseStep
          items={[]}
          color="core-summarize"
          initialAddText="Pick an aggregation function"
          hasAddButton
          isAddButtonDisabled
          renderName={() => ""}
          renderPopover={() => null}
          onRemove={() => undefined}
          onReorder={() => undefined}
        />
      )}
    </Box>
  );

  return (
    <CreateSidebar
      icon="ruler"
      title="New measure"
      name={name}
      onNameChange={setTypedName}
      onClose={onClose}
      footer={
        <>
          <Button onClick={onClose}>Cancel</Button>
          <Button
            variant="filled"
            disabled={!canSave}
            loading={isSaving}
            onClick={handleSave}
          >
            Save and use
          </Button>
        </>
      }
    >
      {hasNotebookPicker ? (
        <>
          <NotebookSection
            label="Table"
            color="background_surface-brand-strong"
            mr={PLAY_BUTTON_SPACE}
          >
            {tableSelect}
          </NotebookSection>
          <NotebookSection
            label="Formula"
            color="core-summarize"
            preview={{ query: aggregation ? query : null, upTo: "aggregation" }}
          >
            {aggregationPicker}
          </NotebookSection>
          <SidebarSection label="Description">
            <Textarea
              aria-label="Description"
              mr={PLAY_BUTTON_SPACE}
              placeholder="This is optional, but helpful"
              minRows={3}
              autosize
              value={description}
              onChange={(event) => setDescription(event.currentTarget.value)}
            />
          </SidebarSection>
        </>
      ) : (
        <>
          <SidebarSection label="Table">{tableSelect}</SidebarSection>
          <SidebarSection label="Definition">
            {aggregationPicker}
          </SidebarSection>
        </>
      )}
      {error && (
        <Text size="sm" c="feedback-negative">
          {error}
        </Text>
      )}
    </CreateSidebar>
  );
}

/** V8: New segment in the side panel, with the notebook's Filter block. */
export function NewSegmentSidebar({
  table: initialTable,
  tableId,
  initialName,
  onDirtyChange,
  onClose,
  onSave,
}: {
  table: string;
  tableId?: TableId;
  initialName: string;
  onDirtyChange: (isDirty: boolean) => void;
  onClose: () => void;
  onSave: (segment: Segment) => void;
}) {
  const { table, query, setQuery } = useTableQuery(initialTable, tableId);
  const hasNotebookPicker = useHasNotebookPicker();
  const tableName = table?.display_name ?? initialTable;
  const [description, setDescription] = useState("");
  const [typedName, setTypedName] = useState<string | null>(
    initialName === "" ? null : initialName,
  );
  const conditions = query
    ? Lib.filters(query, STAGE_INDEX).map(
        (filter) => Lib.displayInfo(query, STAGE_INDEX, filter).displayName,
      )
    : [];
  const name = typedName ?? conditions.join(" and ");
  const canSave = conditions.length > 0 && name.trim() !== "";
  const isDirty =
    conditions.length > 0 ||
    description !== "" ||
    (typedName ?? "") !== initialName;
  useEffect(() => onDirtyChange(isDirty), [isDirty, onDirtyChange]);

  const handleSave = () => {
    if (!query || !canSave) {
      return;
    }
    onSave({
      id: `segment:new-${newKey()}`,
      name: name.trim(),
      table: tableName,
      conditions: Lib.filters(query, STAGE_INDEX).map((filter) =>
        rememberFilter(query, STAGE_INDEX, filter),
      ),
      description: description.trim() || undefined,
    });
  };

  const filterEditor = query ? (
    <SegmentFilterEditor query={query} onChange={setQuery} />
  ) : (
    <ClauseStep
      items={[]}
      color="core-filter"
      initialAddText="Add filters to narrow your answer"
      hasAddButton
      isAddButtonDisabled
      renderName={() => ""}
      renderPopover={() => null}
      onRemove={() => undefined}
      onReorder={() => undefined}
    />
  );

  return (
    <CreateSidebar
      icon="segment"
      title="New segment"
      name={name}
      onNameChange={setTypedName}
      autoFocusName
      onClose={onClose}
      footer={
        <>
          <Button onClick={onClose}>Cancel</Button>
          <Button variant="filled" disabled={!canSave} onClick={handleSave}>
            Save and apply
          </Button>
        </>
      }
    >
      {hasNotebookPicker ? (
        <>
          <NotebookSection
            label="Table"
            color="background_surface-brand-strong"
          >
            {/* The pill's own table, so there's nothing to pick. */}
            <NotebookCell color="background_surface-brand-strong">
              <NotebookCellItem
                color="background_surface-brand-strong"
                readOnly
              >
                <Group gap="xxs" wrap="nowrap">
                  <Icon name="table" />
                  {tableName}
                </Group>
              </NotebookCellItem>
            </NotebookCell>
          </NotebookSection>
          <NotebookSection label="Filter" color="core-filter">
            {filterEditor}
          </NotebookSection>
          <SidebarSection label="Description">
            <Textarea
              aria-label="Description"
              placeholder="This is optional, but helpful"
              minRows={3}
              autosize
              value={description}
              onChange={(event) => setDescription(event.currentTarget.value)}
            />
          </SidebarSection>
        </>
      ) : (
        <>
          <SidebarSection label="Table">
            <TextInput
              leftSection={<Icon name="table" />}
              value={tableName}
              disabled
              readOnly
            />
          </SidebarSection>
          <SidebarSection label="Filtered by">{filterEditor}</SidebarSection>
        </>
      )}
    </CreateSidebar>
  );
}
