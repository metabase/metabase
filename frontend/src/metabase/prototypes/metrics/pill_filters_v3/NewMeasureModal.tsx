import { useMemo, useState } from "react";

import {
  skipToken,
  useCreateMeasureMutation,
  useGetTableQueryMetadataQuery,
  useListDatabasesQuery,
  useListTablesQuery,
} from "metabase/api";
import { useIsV5, useIsV6 } from "metabase/common/metrics/definition-prototype";
import { useMetadataProvider } from "metabase/metadata-store";
import {
  Button,
  DefaultSelectItem,
  Group,
  Icon,
  Modal,
  Select,
  Stack,
  Text,
  TextInput,
} from "metabase/ui";
import * as Lib from "metabase-lib";

import M from "../explorer_v3/CreateModal.module.css";
import { CreateModalTitle } from "../explorer_v3/CreateModalTitle";
import { MEASURE_TABLES } from "../explorer_v3/catalog";

import { CustomExpressionPlaceholder } from "./CustomExpressionPlaceholder";
import CE from "./CustomExpressionPlaceholder.module.css";

const CUSTOM_EXPRESSION = "__custom-expression__";

/**
 * New measure from the definition bar: a named aggregation on one table,
 * saved to the Sample Database for real so the chart can run it.
 */
export function NewMeasureModal({
  table: tableName,
  initialName,
  onClose,
  onCreated,
}: {
  table: string;
  initialName: string;
  onClose: () => void;
  onCreated: (measureId: string) => void;
}) {
  const isV5 = useIsV5();
  const isV6 = useIsV6();
  const [selectedTableId, setSelectedTableId] = useState<string | null>(null);
  const [typedName, setName] = useState(initialName);
  /** V5: until it's typed in, the name follows the aggregation. */
  const [isNameTyped, setIsNameTyped] = useState(!isV5 || initialName !== "");
  const [operatorName, setOperatorName] = useState<string | null>(null);
  const [columnName, setColumnName] = useState<string | null>(null);
  const [isSaving, setIsSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const { data: databases } = useListDatabasesQuery();
  const sample = databases?.data.find((database) => database.is_sample);
  const { data: tables = [] } = useListTablesQuery(
    sample ? { dbId: sample.id } : skipToken,
  );
  const table = tables.find(
    (candidate) =>
      candidate.db_id === sample?.id &&
      (isV5
        ? String(candidate.id) === selectedTableId
        : candidate.display_name === tableName),
  );
  useGetTableQueryMetadataQuery(table ? { id: table.id } : skipToken);
  const provider = useMetadataProvider(sample?.id ?? null);
  const [createMeasure] = useCreateMeasureMutation();

  const baseQuery = useMemo(() => {
    const tableMetadata = table
      ? Lib.tableOrCardMetadata(provider, table.id)
      : null;
    return tableMetadata
      ? Lib.queryFromTableOrCardMetadata(provider, tableMetadata)
      : null;
  }, [provider, table]);
  const operators = useMemo(
    () =>
      baseQuery
        ? Lib.availableAggregationOperators(baseQuery, -1).map((operator) => ({
            operator,
            info: Lib.displayInfo(baseQuery, -1, operator),
          }))
        : [],
    [baseQuery],
  );
  const isCustomExpression = operatorName === CUSTOM_EXPRESSION;
  const operatorOptions = operators.map(({ info }) => ({
    value: info.shortName,
    label: info.displayName,
  }));
  const chosen = operators.find(({ info }) => info.shortName === operatorName);
  const columns = useMemo(
    () =>
      baseQuery && chosen?.info.requiresColumn
        ? Lib.aggregationOperatorColumns(chosen.operator).map((column) => ({
            column,
            info: Lib.displayInfo(baseQuery, -1, column),
          }))
        : [],
    [baseQuery, chosen],
  );
  const chosenColumn = columns.find(({ info }) => info.name === columnName);
  const isComplete =
    chosen != null && (!chosen.info.requiresColumn || chosenColumn != null);
  const currentQuery =
    baseQuery && chosen && isComplete
      ? Lib.aggregate(
          baseQuery,
          -1,
          Lib.aggregationClause(chosen.operator, chosenColumn?.column),
        )
      : null;
  const hasAggregation = currentQuery != null;
  const autoName = currentQuery
    ? Lib.displayInfo(currentQuery, -1, Lib.aggregations(currentQuery, -1)[0])
        .displayName
    : "";
  const name = isNameTyped ? typedName : autoName;
  const canSave = name.trim() !== "" && hasAggregation;

  const handleSave = async () => {
    if (!currentQuery) {
      return;
    }
    const definition = Lib.toJsQuery(currentQuery);
    setIsSaving(true);
    const result = await createMeasure({ name: name.trim(), definition });
    setIsSaving(false);
    if (result.error || !result.data) {
      setError("Couldn’t save this measure.");
      return;
    }
    MEASURE_TABLES[name.trim()] = table?.display_name ?? tableName;
    onCreated(`measure:${result.data.id}`);
  };

  const handleNameChange = (value: string) => {
    setIsNameTyped(true);
    setName(value);
  };

  const nameInput = (
    <TextInput
      label="Name"
      size="md"
      classNames={{ input: M.field }}
      placeholder="Like Revenue"
      value={name}
      onChange={(event) => {
        setIsNameTyped(true);
        setName(event.currentTarget.value);
      }}
      data-autofocus={!isV5 || undefined}
    />
  );

  return (
    <Modal
      opened
      onClose={onClose}
      title={
        <CreateModalTitle
          icon="ruler"
          title="New measure"
          table={isV5 ? undefined : tableName}
          name={isV6 ? name : undefined}
          onNameChange={isV6 ? handleNameChange : undefined}
        />
      }
      size="lg"
      density="relaxed"
      closeButtonProps={{ iconSize: 16 }}
    >
      <Stack gap="xl">
        {!isV5 && nameInput}
        {isV5 && (
          <Select
            label="Table"
            leftSection={<Icon name="table" />}
            size="md"
            classNames={{ input: M.field }}
            placeholder="Pick a table"
            searchable
            data={tables
              .filter((candidate) => candidate.db_id === sample?.id)
              .map((candidate) => ({
                value: String(candidate.id),
                label: candidate.display_name,
              }))}
            value={selectedTableId}
            data-autofocus
            onChange={(value) => {
              setSelectedTableId(value);
              setOperatorName(null);
              setColumnName(null);
            }}
          />
        )}
        <Group gap="md" grow align="flex-start">
          <Select
            label="Aggregation"
            size="md"
            classNames={{
              input: M.field,
              groupLabel: isV6 ? CE.optionsGroupLabel : undefined,
            }}
            placeholder={
              baseQuery
                ? "Pick an aggregation function"
                : table
                  ? "Loading…"
                  : "Select a table first"
            }
            data={
              isV6
                ? [
                    { group: "Functions", items: operatorOptions },
                    {
                      group: "Custom",
                      items: [
                        {
                          value: CUSTOM_EXPRESSION,
                          label: "Custom expression",
                        },
                      ],
                    },
                  ]
                : operatorOptions
            }
            renderOption={({ option, checked }) =>
              option.value === CUSTOM_EXPRESSION ? (
                <Group gap="sm" wrap="nowrap">
                  <Icon name="sum" />
                  <Text fw={700} c="inherit">
                    {option.label}
                  </Text>
                </Group>
              ) : (
                <DefaultSelectItem {...option} selected={checked} />
              )
            }
            value={operatorName}
            disabled={!baseQuery}
            onChange={(value) => {
              setOperatorName(value);
              setColumnName(null);
            }}
          />
          {chosen?.info.requiresColumn && (
            <Select
              label="Of"
              size="md"
              classNames={{ input: M.field }}
              placeholder="Pick a column"
              searchable
              data={columns.map(({ info }) => ({
                value: info.name,
                label: info.displayName,
              }))}
              value={columnName}
              onChange={setColumnName}
            />
          )}
        </Group>
        {isCustomExpression && <CustomExpressionPlaceholder />}
        {isV5 && !isV6 && nameInput}
        {error && (
          <Text size="sm" c="feedback-negative">
            {error}
          </Text>
        )}
      </Stack>
      <Modal.Footer>
        <Button onClick={onClose}>Cancel</Button>
        <Button
          variant="filled"
          disabled={!canSave}
          loading={isSaving}
          onClick={handleSave}
        >
          Save and add
        </Button>
      </Modal.Footer>
    </Modal>
  );
}
