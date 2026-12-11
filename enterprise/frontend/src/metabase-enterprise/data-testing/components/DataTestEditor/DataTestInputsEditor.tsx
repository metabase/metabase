import { t } from "ttag";

import { Box, Card, Divider, TextInput } from "metabase/ui";

import { DataTestSection } from "../DataTestSection";

import E from "./DataTestEditor.module.css";
import {
  DataTestEditorAddMenu,
  DataTestEditorCardHeader,
  type DataTestEditorChoice,
} from "./DataTestEditorCardHeader";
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
  const formatChoices = getFormatChoices();
  const updateInput = (key: string, input: DataTestInputDraft) =>
    onChange(inputs.map((current) => (current.key === key ? input : current)));

  return (
    <DataTestSection
      label={t`Inputs`}
      description={description}
      action={
        <DataTestEditorAddMenu
          label={t`Add input`}
          choicesLabel={t`Data from`}
          choices={formatChoices}
          onAdd={(format) =>
            onChange([...inputs, { ...getNewInputDraft(), format }])
          }
        />
      }
    >
      {inputs.map((input, index) => (
        <DataTestInputEditor
          key={input.key}
          input={input}
          index={index}
          formatChoices={formatChoices}
          onChange={(newInput) => updateInput(input.key, newInput)}
          onRemove={() =>
            onChange(inputs.filter((current) => current.key !== input.key))
          }
        />
      ))}
    </DataTestSection>
  );
}

function getFormatChoices(): DataTestEditorChoice<DataTestInputFormat>[] {
  return [
    { value: "rows", label: t`Rows`, icon: "table2" },
    { value: "sql", label: t`SQL query`, icon: "sql" },
    { value: "fixture", label: t`Test fixture`, icon: "test_tube" },
  ];
}

function getTableText({ schema, tableName }: DataTestInputDraft) {
  return schema !== "" ? `${schema}.${tableName}` : tableName;
}

function parseTableText(text: string) {
  const dotIndex = text.indexOf(".");
  return dotIndex === -1
    ? { schema: "", tableName: text }
    : { schema: text.slice(0, dotIndex), tableName: text.slice(dotIndex + 1) };
}

type DataTestInputEditorProps = {
  input: DataTestInputDraft;
  index: number;
  formatChoices: DataTestEditorChoice<DataTestInputFormat>[];
  onChange: (input: DataTestInputDraft) => void;
  onRemove: () => void;
};

function DataTestInputEditor({
  input,
  index,
  formatChoices,
  onChange,
  onRemove,
}: DataTestInputEditorProps) {
  const tableName = getInputTableName(input);
  const label = tableName !== "" ? tableName : t`Input ${index + 1}`;

  return (
    <Card
      shadow="none"
      withBorder
      p={0}
      aria-label={label}
      data-testid="data-test-input"
    >
      <DataTestEditorCardHeader
        icon="table2"
        label={label}
        removeLabel={t`Remove input`}
        choicesLabel={t`Data from`}
        choices={formatChoices}
        value={input.format}
        onChoose={(format) => onChange({ ...input, format })}
        onRemove={onRemove}
      >
        <TextInput
          maw={360}
          aria-label={t`Table`}
          placeholder={t`schema.table`}
          fw="bold"
          classNames={{ input: E.inlineInput }}
          value={getTableText(input)}
          onChange={(event) =>
            onChange({ ...input, ...parseTableText(event.target.value) })
          }
        />
      </DataTestEditorCardHeader>
      <Divider />
      {input.format === "fixture" && (
        <Box px="lg" py="md">
          <DataTestFixturePicker
            label={t`Test fixture of ${label}`}
            fixtureId={input.fixtureId}
            onChange={(fixtureId) => onChange({ ...input, fixtureId })}
          />
        </Box>
      )}
      {input.format === "rows" && (
        <DataTestRowsEditor
          label={t`Rows of ${label}`}
          rows={input.rows}
          onChange={(rows) => onChange({ ...input, rows })}
        />
      )}
      {input.format === "sql" && (
        <DataTestSqlEditor
          label={t`Query of ${label}`}
          value={input.sql}
          placeholder={t`SELECT 1 AS id`}
          onChange={(sql) => onChange({ ...input, sql })}
        />
      )}
    </Card>
  );
}
