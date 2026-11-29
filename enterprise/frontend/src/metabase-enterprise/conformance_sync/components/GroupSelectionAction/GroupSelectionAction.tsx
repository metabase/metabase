import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import type { ConformanceGroupSelectionActionProps } from "metabase/plugins";
import { Box, Button, Icon, Tooltip } from "metabase/ui";
import {
  useListConformanceDeclarationsQuery,
  useListDatabaseConformanceGroupsQuery,
} from "metabase-enterprise/api";
import type { ConformanceDeclaration } from "metabase-types/api";

import { useOpenDeclaration } from "../../hooks/use-open-declaration";
import { useTables } from "../../hooks/use-tables";
import { GroupingModal } from "../GroupingModal";

import {
  getGroupingTarget,
  isTargetDeclared,
  isTargetGrouped,
  needsSelectedTables,
} from "./utils";

const NO_TABLE_IDS: number[] = [];

/**
 * "Group as partitioned table" for 2 or more tables of one schema, "Group as shards" for 2 or more schemas of one
 * database; nothing for another selection, and nothing when every selected table is already a partition or every
 * selected schema is already a shard. Disabled when a selected table or schema is already grouped by hand.
 */
export function GroupSelectionAction({
  tableIds,
  schemaIds,
  databaseIds,
  onGrouped,
}: ConformanceGroupSelectionActionProps) {
  const needsTables = needsSelectedTables({
    tableIds,
    schemaIds,
    databaseIds,
  });
  const tables = useTables(needsTables ? tableIds : NO_TABLE_IDS);
  const target =
    needsTables && tables == null
      ? null
      : getGroupingTarget({ tables: tables ?? [], schemaIds, databaseIds });
  const { data: declarations } = useListConformanceDeclarationsQuery(
    target?.databaseId ?? skipToken,
  );
  const { data: groups } = useListDatabaseConformanceGroupsQuery(
    target?.databaseId ?? skipToken,
  );
  const [isModalOpen, { open: openModal, close: closeModal }] = useDisclosure();
  const openDeclaration = useOpenDeclaration("data-studio");

  // an open form stays open while the lists load again after a save
  const isGrouped =
    target != null &&
    groups != null &&
    isTargetGrouped(target, tables ?? [], groups);
  if (target == null || (isGrouped && !isModalOpen)) {
    return null;
  }

  const isDeclared =
    declarations != null && isTargetDeclared(target, declarations);
  const label =
    target.kind === "PARTITION"
      ? t`Group as partitioned table`
      : t`Group as shards`;

  const handleSaved = async (declaration: ConformanceDeclaration) => {
    closeModal();
    await openDeclaration(declaration);
    onGrouped();
  };

  return (
    <>
      <Tooltip
        label={
          target.kind === "PARTITION"
            ? t`A selected table is already grouped by hand`
            : t`A selected schema is already grouped by hand`
        }
        disabled={!isDeclared}
      >
        {/* a disabled button gets no mouse events, so the tooltip needs a wrapper */}
        <Box data-testid="group-selection-action">
          <Button
            fullWidth
            leftSection={<Icon name="folder" />}
            disabled={declarations == null || groups == null || isDeclared}
            onClick={openModal}
          >
            {label}
          </Button>
        </Box>
      </Tooltip>

      {isModalOpen && (
        <GroupingModal
          databaseId={target.databaseId}
          kind={target.kind}
          initialMemberKeys={target.memberKeys}
          onSaved={handleSaved}
          onClose={closeModal}
        />
      )}
    </>
  );
}
