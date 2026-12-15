/* eslint-disable boundaries/element-types -- throwaway prototype: embeds the real measure editor. */
import { type ReactNode, useState } from "react";

import { useGetMeasureQuery, useUpdateMeasureMutation } from "metabase/api";
import { EditableText } from "metabase/common/components/EditableText";
import { useLoadTableWithMetadata } from "metabase/common/data-studio/hooks/use-load-table-with-metadata";
import { useMeasureQuery } from "metabase/data-studio/measures/hooks/use-measure-query";
import { MeasureAggregationPicker } from "metabase/querying/measures";
import {
  ActionIcon,
  Box,
  Button,
  Group,
  Icon,
  Loader,
  Stack,
  Text,
  Textarea,
  Tooltip,
} from "metabase/ui";
import * as Lib from "metabase-lib";
import type { Measure } from "metabase-types/api";
import type { IconName } from "metabase-types/api/icon";

import { useInlineMeasures } from "./inlineCreate";

export const SIDEBAR_WIDTH = 560;

/** The side panel's frame: icon, editable name, open in a new tab and close. */
export function EntitySidebar({
  icon,
  name,
  href,
  onRename,
  onClose,
  children,
}: {
  icon: IconName;
  name: string;
  href: string;
  onRename: (name: string) => void;
  onClose: () => void;
  children: ReactNode;
}) {
  return (
    <Stack
      flex={`0 0 ${SIDEBAR_WIDTH}px`}
      w={SIDEBAR_WIDTH}
      h="100%"
      gap={0}
      bg="background_page-primary"
      style={{ borderLeft: "1px solid var(--mb-color-border-neutral)" }}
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
          c={icon === "ruler" ? "core-summarize" : "core-brand"}
        />
        <Box flex={1} miw={0} fz="lg" fw="bold">
          <EditableText initialValue={name} onChange={onRename} />
        </Box>
        <Tooltip label="Open in a new tab">
          <ActionIcon
            component="a"
            href={href}
            target="_blank"
            variant="subtle"
            c="text-secondary"
            aria-label="Open in a new tab"
          >
            <Icon name="external" />
          </ActionIcon>
        </Tooltip>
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
        {children}
      </Box>
    </Stack>
  );
}

/** A measure's Definition, as on its Data Studio page, in the side panel. */
export function MeasureSidebar({
  measureId,
  onClose,
}: {
  measureId: number;
  onClose: () => void;
}) {
  const { data: measure } = useGetMeasureQuery(measureId);
  const { table } = useLoadTableWithMetadata(measure?.table_id, {
    includeForeignTables: true,
  });
  if (!measure || !table) {
    return (
      <EntitySidebar
        icon="ruler"
        name=""
        href="#"
        onRename={() => undefined}
        onClose={onClose}
      >
        <Loader m="xl" />
      </EntitySidebar>
    );
  }
  return (
    <MeasureSidebarBody
      measure={measure}
      tableName={table.display_name}
      onClose={onClose}
    />
  );
}

/** Saves every change at once; Revert puts back the measure as it was when opened. */
function MeasureSidebarBody({
  measure,
  tableName,
  onClose,
}: {
  measure: Measure;
  tableName: string;
  onClose: () => void;
}) {
  const [updateMeasure] = useUpdateMeasureMutation();
  const inlineMeasures = useInlineMeasures();
  const [original] = useState(measure);
  const [definition, setDefinition] = useState(measure.definition);
  const [description, setDescription] = useState(measure.description ?? "");
  const { query } = useMeasureQuery(definition);

  const save = (changes: Pick<Measure, "definition" | "description">) =>
    updateMeasure({
      id: measure.id,
      ...changes,
      description: changes.description?.trim() || undefined,
      revision_message: "Updated from a metric",
    });

  const isDirty =
    description !== (original.description ?? "") ||
    !Lib.areQueriesEqual(definition, original.definition);
  const revert = () => {
    setDefinition(original.definition);
    setDescription(original.description ?? "");
    save({
      definition: original.definition,
      description: original.description,
    });
  };

  return (
    <EntitySidebar
      icon="ruler"
      name={measure.name}
      href={`/data-studio/library/tables/${measure.table_id}/measures/${measure.id}`}
      onRename={(name) =>
        inlineMeasures.rename(`measure:${measure.id}`, measure.name, name)
      }
      onClose={onClose}
    >
      {query ? (
        <Stack gap="xl" p="lg">
          <SidebarSection label="Table">
            <Group gap="sm" wrap="nowrap">
              <Icon name="table" c="text-secondary" />
              <Text fw="bold">{tableName}</Text>
            </Group>
          </SidebarSection>
          <SidebarSection label="Definition">
            <MeasureAggregationPicker
              query={query}
              onChange={(next) => {
                const nextDefinition = Lib.toJsQuery(next);
                setDefinition(nextDefinition);
                save({ definition: nextDefinition, description });
              }}
            />
          </SidebarSection>
          <SidebarSection label="Description">
            <Textarea
              placeholder="Only if it really needs it"
              value={description}
              onChange={(event) => setDescription(event.currentTarget.value)}
              onBlur={() => save({ definition, description })}
              autosize
              minRows={3}
            />
          </SidebarSection>
          {isDirty && <RevertChangesButton onClick={revert} />}
        </Stack>
      ) : (
        <Loader m="xl" />
      )}
    </EntitySidebar>
  );
}

/** Under a panel's content, only while there are changes to undo. */
export function RevertChangesButton({ onClick }: { onClick: () => void }) {
  return (
    <Button
      variant="subtle"
      leftSection={<Icon name="undo" />}
      w="fit-content"
      onClick={onClick}
    >
      Revert changes
    </Button>
  );
}

function SidebarSection({
  label,
  children,
}: {
  label: string;
  children: ReactNode;
}) {
  return (
    <Stack gap="sm">
      <Text size="sm" fw="bold" c="text-secondary">
        {label}
      </Text>
      {children}
    </Stack>
  );
}
