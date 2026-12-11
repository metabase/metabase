import { t } from "ttag";

import {
  Box,
  Button,
  Card,
  Divider,
  Group,
  Icon,
  SegmentedControl,
  Text,
  TextInput,
} from "metabase/ui";

import { DataTestSection } from "../DataTestSection";

import E from "./DataTestEditor.module.css";
import { DataTestEditorCardHeader } from "./DataTestEditorCardHeader";
import { DataTestFixturePicker } from "./DataTestFixturePicker";
import { DataTestRowsEditor } from "./DataTestRowsEditor";
import { DataTestSqlEditor } from "./DataTestSqlEditor";
import {
  type DataTestInputDraft,
  type DataTestInputFormat,
  getInputTableName,
  getNewInputDraft,
} from "./drafts";

type DataTestInputsEditorProps = {
  description: string;
  inputs: DataTestInputDraft[];
  onChange: (inputs: DataTestInputDraft[]) => void;
};

export function DataTestInputsEditor({
  description,
  inputs,
  onChange,
}: DataTestInputsEditorProps) {
  const updateInput = (key: string, input: DataTestInputDraft) =>
    onChange(inputs.map((current) => (current.key === key ? input : current)));

  return (
    <DataTestSection label={t`Inputs`} description={description}>
      {inputs.map((input, index) => (
        <DataTestInputEditor
          key={input.key}
          input={input}
          index={index}
          onChange={(newInput) => updateInput(input.key, newInput)}
          onRemove={() =>
            onChange(inputs.filter((current) => current.key !== input.key))
          }
        />
      ))}
      <Group>
        <Button
          variant="subtle"
          leftSection={<Icon name="add" />}
          onClick={() => onChange([...inputs, getNewInputDraft()])}
        >
          {t`Add input`}
        </Button>
      </Group>
    </DataTestSection>
  );
}

type DataTestInputEditorProps = {
  input: DataTestInputDraft;
  index: number;
  onChange: (input: DataTestInputDraft) => void;
  onRemove: () => void;
};

function getFormatOptions(): { value: DataTestInputFormat; label: string }[] {
  return [
    { value: "rows", label: t`Rows` },
    { value: "sql", label: t`SQL` },
    { value: "fixture", label: t`Test fixture` },
  ];
}

function DataTestInputEditor({
  input,
  index,
  onChange,
  onRemove,
}: DataTestInputEditorProps) {
  const tableName = getInputTableName(input);
  const label = tableName !== "" ? tableName : t`Input ${index + 1}`;

  return (
    <Card withBorder p={0} aria-label={label} data-testid="data-test-input">
      <DataTestEditorCardHeader
        icon="table2"
        removeLabel={t`Remove ${label}`}
        onRemove={onRemove}
        actions={
          <SegmentedControl
            aria-label={t`Data source of ${label}`}
            data={getFormatOptions()}
            value={input.format}
            onChange={(format) => onChange({ ...input, format })}
          />
        }
      >
        <TextInput
          aria-label={t`Schema`}
          placeholder={t`schema`}
          classNames={{ input: E.secondaryInlineInput }}
          w={`${Math.max(input.schema.length, 6) + 2}ch`}
          value={input.schema}
          onChange={(event) =>
            onChange({ ...input, schema: event.target.value })
          }
        />
        <Text c="text-secondary" px={2}>
          .
        </Text>
        <TextInput
          aria-label={t`Table`}
          placeholder={t`table`}
          fw="bold"
          classNames={{ input: E.inlineInput }}
          flex={1}
          value={input.tableName}
          onChange={(event) =>
            onChange({ ...input, tableName: event.target.value })
          }
        />
      </DataTestEditorCardHeader>
      {input.format === "fixture" && (
        <>
          <Divider />
          <Box px="lg" py="md">
            <DataTestFixturePicker
              label={t`Test fixture of ${label}`}
              fixtureId={input.fixtureId}
              onChange={(fixtureId) => onChange({ ...input, fixtureId })}
            />
          </Box>
        </>
      )}
      {input.format === "rows" && (
        <>
          <Divider />
          <DataTestRowsEditor
            label={t`Rows of ${label}`}
            rows={input.rows}
            onChange={(rows) => onChange({ ...input, rows })}
          />
        </>
      )}
      {input.format === "sql" && (
        <>
          <Divider />
          <DataTestSqlEditor
            label={t`Query of ${label}`}
            value={input.sql}
            placeholder={t`SELECT 1 AS id`}
            onChange={(sql) => onChange({ ...input, sql })}
          />
        </>
      )}
    </Card>
  );
}
