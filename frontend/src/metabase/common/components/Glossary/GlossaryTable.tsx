import type { AriaAttributes, KeyboardEvent } from "react";
import { useMemo, useState } from "react";
import { t } from "ttag";

import type {
  CreateGlossaryRequest,
  UpdateGlossaryRequest,
} from "metabase/api";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { NoObjectError } from "metabase/common/components/errors/NoObjectError";
import { useSetting } from "metabase/settings";
import {
  Box,
  Button,
  Card,
  Center,
  Flex,
  Icon,
  SortableHeaderPill,
  Stack,
  TextInput,
} from "metabase/ui";
import type { GlossaryItem, SortDirection } from "metabase-types/api";

import { EmptyState } from "../EmptyState";
import { EntityEmptyState } from "../EntityEmptyState";

import S from "./Glossary.module.css";
import { GlossaryNewRow } from "./GlossaryNewRow";
import { GlossaryRow } from "./GlossaryRow";
import type { GlossaryField, GlossarySort } from "./types";
import { getNextSort, getVisibleItems, isDuplicateTerm } from "./utils";

const TERM_COLUMN_WIDTH = "22.5%";
const ACTIONS_COLUMN_WIDTH = "4rem";
const COLUMN_COUNT = 3;

const EMPTY_DRAFT: CreateGlossaryRequest = { term: "", definition: "" };

const ARIA_SORT = {
  asc: "ascending",
  desc: "descending",
} as const satisfies Record<SortDirection, AriaAttributes["aria-sort"]>;

export type GlossaryTableProps = {
  glossary: GlossaryItem[];
  /** While the terms load, the table shows its headings and neither empty state. */
  isLoading?: boolean;
  readOnly?: boolean;
  /** Resolves to whether the term was saved; the new row reopens with the draft when it was not. */
  onCreate: (draft: CreateGlossaryRequest) => Promise<boolean>;
  onEdit: (request: UpdateGlossaryRequest) => void;
  onDelete: (id: GlossaryItem["id"]) => Promise<void>;
};

export function GlossaryTable({
  glossary,
  isLoading = false,
  readOnly = false,
  onCreate,
  onEdit,
  onDelete,
}: GlossaryTableProps) {
  const [newRowDraft, setNewRowDraft] = useState<CreateGlossaryRequest | null>(
    null,
  );
  const [searchQuery, setSearchQuery] = useState("");
  const [sort, setSort] = useState<GlossarySort | null>(null);
  const [deletingItem, setDeletingItem] = useState<GlossaryItem | null>(null);
  const metabotName = useSetting("metabot-name");

  const trimmedSearchQuery = searchQuery.trim();
  const visibleItems = useMemo(
    () => getVisibleItems(glossary, trimmedSearchQuery, sort),
    [glossary, trimmedSearchQuery, sort],
  );

  const isEmpty = !isLoading && glossary.length === 0 && newRowDraft == null;

  const handleSort = (field: GlossaryField) => {
    setSort((sort) => getNextSort(sort, field));
  };

  const handleCreate = async (draft: CreateGlossaryRequest) => {
    // Close at once so the optimistic entry does not flag the open row's term as a duplicate
    setNewRowDraft(null);
    const isSaved = await onCreate(draft);
    if (!isSaved) {
      setNewRowDraft((currentDraft) => currentDraft ?? draft);
    }
  };

  const handleDelete = async () => {
    if (deletingItem) {
      await onDelete(deletingItem.id);
      setDeletingItem(null);
    }
  };

  return (
    <Stack flex={1} mih={0}>
      <Flex gap="lg">
        <TextInput
          placeholder={t`Search...`}
          leftSection={<Icon name="search" />}
          bdrs="sm"
          flex="1"
          value={searchQuery}
          onChange={(event) => setSearchQuery(event.target.value)}
        />
        {!readOnly && (
          <Button
            leftSection={<Icon name="add" />}
            onClick={() => setNewRowDraft(EMPTY_DRAFT)}
          >
            {t`New term`}
          </Button>
        )}
      </Flex>
      {isEmpty && (
        <Card withBorder shadow="none" p={0}>
          <EntityEmptyState
            icon="glossary"
            title={t`No terms yet`}
            description={t`Define terms to help your team and ${metabotName} understand your data.`}
            actionLabel={readOnly ? undefined : t`New term`}
            onActionClick={() => setNewRowDraft(EMPTY_DRAFT)}
          />
        </Card>
      )}
      {!isEmpty && (
        <Card withBorder shadow="none" p={0} mih={0}>
          <Box className={S.scrollArea}>
            <table className={S.table}>
              <colgroup>
                <col style={{ width: TERM_COLUMN_WIDTH }} />
                <col />
                <col style={{ width: ACTIONS_COLUMN_WIDTH }} />
              </colgroup>
              <thead>
                <tr>
                  <SortableHeaderCell
                    name={t`Term`}
                    field="term"
                    sort={sort}
                    onSort={handleSort}
                  />
                  <SortableHeaderCell
                    name={t`Definition`}
                    field="definition"
                    sort={sort}
                    onSort={handleSort}
                  />
                  <th aria-label={readOnly ? undefined : t`Actions`} />
                </tr>
              </thead>
              <tbody>
                {newRowDraft != null && (
                  <GlossaryNewRow
                    initialDraft={newRowDraft}
                    isTermTaken={(term) => isDuplicateTerm(glossary, term)}
                    onSave={handleCreate}
                    onCancel={() => setNewRowDraft(null)}
                  />
                )}
                {visibleItems.map((item) => {
                  // The API gives an entry a negative id until the server confirms it
                  const isPending = item.id < 0;
                  return (
                    <GlossaryRow
                      key={item.id}
                      item={item}
                      readOnly={readOnly || isPending}
                      isTermTaken={(term) =>
                        isDuplicateTerm(glossary, term, item.id)
                      }
                      onEdit={onEdit}
                      onDeleteClick={setDeletingItem}
                    />
                  );
                })}
                {!isLoading &&
                  newRowDraft == null &&
                  visibleItems.length === 0 && (
                    <tr>
                      <td colSpan={COLUMN_COUNT}>
                        <Center mb="lg">
                          <EmptyState
                            message={t`No results for "${trimmedSearchQuery}"`}
                            illustrationElement={<NoObjectError mb="-1.5rem" />}
                          />
                        </Center>
                      </td>
                    </tr>
                  )}
              </tbody>
            </table>
          </Box>
        </Card>
      )}
      <ConfirmModal
        opened={deletingItem != null}
        title={t`Delete “${deletingItem?.term}”?`}
        confirmButtonText={t`Delete`}
        message={t`This can't be undone.`}
        onClose={() => setDeletingItem(null)}
        onConfirm={handleDelete}
      />
    </Stack>
  );
}

type SortableHeaderCellProps = {
  name: string;
  field: GlossaryField;
  sort: GlossarySort | null;
  onSort: (field: GlossaryField) => void;
};

function SortableHeaderCell({
  name,
  field,
  sort,
  onSort,
}: SortableHeaderCellProps) {
  const direction = sort?.column === field ? sort.direction : undefined;

  const handleKeyDown = (event: KeyboardEvent) => {
    if (event.key === "Enter" || event.key === " ") {
      event.preventDefault();
      onSort(field);
    }
  };

  return (
    <th
      aria-sort={direction && ARIA_SORT[direction]}
      tabIndex={0}
      onClick={() => onSort(field)}
      onKeyDown={handleKeyDown}
    >
      <Flex>
        <SortableHeaderPill name={name} sort={direction} />
      </Flex>
    </th>
  );
}
