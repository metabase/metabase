import cx from "classnames";
import { useId, useState } from "react";
import { t } from "ttag";

import {
  ActionIcon,
  Button,
  Card,
  Code,
  FileInput,
  Group,
  Icon,
  SegmentedControl,
  Stack,
  Text,
  Textarea,
  Tooltip,
} from "metabase/ui";
import type { DataTestColumn } from "metabase-types/api";

import { trackTestFixtureCsvUploaded } from "../../analytics";

import S from "./TestFixtureEditor.module.css";
import {
  CAST_TYPE_SUGGESTIONS,
  type TestFixtureDraft,
  type TestFixtureParseResult,
  addColumn,
  addRow,
  formatCellText,
  formatDraftAsCsv,
  formatDraftAsJson,
  parseCsvDraft,
  parseJsonDraft,
  removeColumn,
  removeRow,
  renameColumn,
  setCell,
  setColumnCastType,
} from "./utils";

export type TestFixtureEditorMode = "table" | "csv" | "json";

type TestFixtureDraftProps = {
  draft: TestFixtureDraft;
  onChange: (draft: TestFixtureDraft) => void;
};

type TestFixtureEditorProps = TestFixtureDraftProps & {
  mode: TestFixtureEditorMode;
  textError: string | undefined;
  onModeChange: (mode: TestFixtureEditorMode) => void;
  onTextErrorChange: (error: string | undefined) => void;
};

export function TestFixtureEditor({
  draft,
  mode,
  textError,
  onChange,
  onModeChange,
  onTextErrorChange,
}: TestFixtureEditorProps) {
  const isSwitchDisabled = textError !== undefined;

  return (
    <Stack gap="md">
      <SegmentedControl
        w="fit-content"
        value={mode}
        onChange={(value) => onModeChange(getEditorMode(value))}
        data={[
          { value: "table", label: t`Table`, disabled: isSwitchDisabled },
          { value: "csv", label: t`CSV`, disabled: isSwitchDisabled },
          { value: "json", label: t`JSON`, disabled: isSwitchDisabled },
        ]}
      />
      {mode === "table" && (
        <TestFixtureTableEditor draft={draft} onChange={onChange} />
      )}
      {mode === "csv" && (
        <TestFixtureCsvEditor
          draft={draft}
          error={textError}
          onChange={onChange}
          onErrorChange={onTextErrorChange}
        />
      )}
      {mode === "json" && (
        <TestFixtureJsonEditor
          draft={draft}
          error={textError}
          onChange={onChange}
          onErrorChange={onTextErrorChange}
        />
      )}
    </Stack>
  );
}

function getEditorMode(value: string): TestFixtureEditorMode {
  return value === "csv" || value === "json" ? value : "table";
}

function TestFixtureTableEditor({ draft, onChange }: TestFixtureDraftProps) {
  const typeListId = useId();

  return (
    <Stack gap="sm">
      <datalist id={typeListId}>
        {CAST_TYPE_SUGGESTIONS.map((castType) => (
          <option key={castType} value={castType} />
        ))}
      </datalist>
      <Card withBorder p={0} style={{ overflowX: "auto" }}>
        <table className={S.table}>
          <thead>
            <tr>
              <th className={S.rowNumber} />
              {draft.columns.map((column, index) => (
                <ColumnHeaderEditor
                  key={index}
                  column={column}
                  index={index}
                  typeListId={typeListId}
                  onRename={(name) =>
                    onChange(renameColumn(draft, index, name))
                  }
                  onCastTypeChange={(castType) =>
                    onChange(setColumnCastType(draft, index, castType))
                  }
                  onRemove={() => onChange(removeColumn(draft, index))}
                />
              ))}
              <th className={S.rowNumber}>
                <Tooltip label={t`Add column`}>
                  <ActionIcon
                    m="xs"
                    aria-label={t`Add column`}
                    onClick={() => onChange(addColumn(draft))}
                  >
                    <Icon name="add" />
                  </ActionIcon>
                </Tooltip>
              </th>
            </tr>
          </thead>
          <tbody>
            {draft.rows.map((cells, rowIndex) => (
              <tr key={rowIndex} className={S.row}>
                <td className={S.rowNumber}>
                  <span className={S.rowNumberLabel}>{rowIndex + 1}</span>
                  <span className={S.rowAction}>
                    <ActionIcon
                      size="sm"
                      aria-label={t`Remove row ${rowIndex + 1}`}
                      onClick={() => onChange(removeRow(draft, rowIndex))}
                    >
                      <Icon name="trash" size={12} />
                    </ActionIcon>
                  </span>
                </td>
                {draft.columns.map((column, columnIndex) => (
                  <td key={columnIndex}>
                    <input
                      className={S.cellInput}
                      value={formatCellText(cells[columnIndex])}
                      placeholder="null"
                      aria-label={t`Row ${rowIndex + 1}, ${column.name}`}
                      onChange={(event) =>
                        onChange(
                          setCell(
                            draft,
                            rowIndex,
                            columnIndex,
                            event.target.value,
                          ),
                        )
                      }
                    />
                  </td>
                ))}
                <td />
              </tr>
            ))}
          </tbody>
        </table>
        {draft.rows.length === 0 && (
          <Text c="text-secondary" p="md">{t`No rows yet.`}</Text>
        )}
      </Card>
      <Button
        w="fit-content"
        leftSection={<Icon name="add" />}
        disabled={draft.columns.length === 0}
        onClick={() => onChange(addRow(draft))}
      >{t`Add row`}</Button>
    </Stack>
  );
}

type ColumnHeaderEditorProps = {
  column: DataTestColumn;
  index: number;
  typeListId: string;
  onRename: (name: string) => void;
  onCastTypeChange: (castType: string) => void;
  onRemove: () => void;
};

function ColumnHeaderEditor({
  column,
  index,
  typeListId,
  onRename,
  onCastTypeChange,
  onRemove,
}: ColumnHeaderEditorProps) {
  const position = index + 1;

  return (
    <th className={S.columnHeader}>
      <input
        className={cx(S.cellInput, S.nameInput)}
        value={column.name}
        placeholder={t`Column name`}
        aria-label={t`Name of column ${position}`}
        onChange={(event) => onRename(event.target.value)}
      />
      <input
        className={cx(S.cellInput, S.typeInput)}
        value={column.cast_type}
        list={typeListId}
        placeholder={t`Type`}
        aria-label={t`Type of column ${position}`}
        onChange={(event) => onCastTypeChange(event.target.value)}
      />
      <ActionIcon
        className={S.columnRemove}
        size="sm"
        aria-label={t`Remove column ${position}`}
        onClick={onRemove}
      >
        <Icon name="close" size={12} />
      </ActionIcon>
    </th>
  );
}

type TextEditorProps = TestFixtureDraftProps & {
  error: string | undefined;
  onErrorChange: (error: string | undefined) => void;
};

type TextDraftOpts = TextEditorProps & {
  formatDraft: (draft: TestFixtureDraft) => string;
  parseText: (text: string) => TestFixtureParseResult;
};

function useTextDraft({
  draft,
  onChange,
  onErrorChange,
  formatDraft,
  parseText,
}: TextDraftOpts) {
  const [text, setText] = useState(() => formatDraft(draft));

  const handleTextChange = (newText: string) => {
    setText(newText);
    const result = parseText(newText);
    onErrorChange(result.error);
    if (result.draft !== undefined) {
      onChange(result.draft);
    }
    return result;
  };

  return { text, handleTextChange };
}

function TestFixtureCsvEditor(props: TextEditorProps) {
  const { draft, error } = props;
  const [knownColumns] = useState(draft.columns);
  const { text, handleTextChange } = useTextDraft({
    ...props,
    formatDraft: formatDraftAsCsv,
    parseText: (newText) => parseCsvDraft(newText, knownColumns),
  });

  const handleFileChange = async (file: File | null) => {
    if (file !== null) {
      const { error } = handleTextChange(await file.text());
      trackTestFixtureCsvUploaded({
        result: error === undefined ? "success" : "failure",
      });
    }
  };

  return (
    <Stack gap="sm">
      <Group justify="space-between">
        <Text c="text-secondary">
          {t`The first line names the columns. A new column's type is guessed from its values.`}
        </Text>
        <FileInput
          w={240}
          accept=".csv,text/csv"
          placeholder={t`Upload a CSV file`}
          leftSection={<Icon name="upload" />}
          aria-label={t`Upload a CSV file`}
          fileInputProps={{ "aria-label": t`CSV file` }}
          onChange={handleFileChange}
        />
      </Group>
      <TextDraftInput
        text={text}
        error={error}
        ariaLabel={t`Rows as CSV`}
        onChange={handleTextChange}
      />
      {draft.columns.length > 0 && (
        <Group gap="xs">
          <Text c="text-secondary">{t`Column types:`}</Text>
          {draft.columns.map((column, index) => (
            <Code key={index}>{`${column.name} ${column.cast_type}`}</Code>
          ))}
        </Group>
      )}
    </Stack>
  );
}

function TestFixtureJsonEditor(props: TextEditorProps) {
  const { text, handleTextChange } = useTextDraft({
    ...props,
    formatDraft: formatDraftAsJson,
    parseText: parseJsonDraft,
  });

  return (
    <TextDraftInput
      text={text}
      error={props.error}
      ariaLabel={t`Columns and rows as JSON`}
      onChange={handleTextChange}
    />
  );
}

type TextDraftInputProps = {
  text: string;
  error: string | undefined;
  ariaLabel: string;
  onChange: (text: string) => void;
};

function TextDraftInput({
  text,
  error,
  ariaLabel,
  onChange,
}: TextDraftInputProps) {
  return (
    <Textarea
      value={text}
      error={error}
      aria-label={ariaLabel}
      autosize
      minRows={8}
      maxRows={24}
      styles={{ input: { fontFamily: "var(--mantine-font-family-monospace)" } }}
      spellCheck={false}
      onChange={(event) => onChange(event.target.value)}
    />
  );
}
