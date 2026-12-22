import type { RowSelectionState } from "@tanstack/react-table";
import {
  type ChangeEvent,
  type Dispatch,
  type SetStateAction,
  useMemo,
  useRef,
  useState,
} from "react";
import { msgid, ngettext, t } from "ttag";

import { UploadInput } from "metabase/common/components/upload";
import { useMetadataToasts } from "metabase/common/hooks";
import { ActionIcon, Button, Group, Icon, Text, Tooltip } from "metabase/ui";

import {
  type TestFixtureImportFormat,
  trackTestFixtureImported,
} from "../../analytics";
import type { TestFixtureDraft } from "../../test-fixtures";
import {
  TestFixtureGrid,
  type TestFixtureGridEditing,
} from "../TestFixtureGrid";

import {
  addColumn,
  addRow,
  parseFixtureFile,
  removeColumn,
  removeRows,
  setCell,
  setColumn,
} from "./utils";

const FIXTURE_FILE_INPUT_ID = "test-fixture-file-input";

type TestFixtureEditorProps = {
  draft: TestFixtureDraft;
  onChange: Dispatch<SetStateAction<TestFixtureDraft>>;
};

export function TestFixtureEditor({ draft, onChange }: TestFixtureEditorProps) {
  const [rowSelection, setRowSelection] = useState<RowSelectionState>({});
  const selectedRowIndexes = Object.keys(rowSelection)
    .filter((key) => rowSelection[key])
    .map(Number);

  const editing = useMemo(
    (): TestFixtureGridEditing => ({
      onCellChange: (rowIndex, columnIndex, text) =>
        onChange((draft) => setCell(draft, rowIndex, columnIndex, text)),
      onColumnChange: (columnIndex, column) =>
        onChange((draft) => setColumn(draft, columnIndex, column)),
      onColumnRemove: (columnIndex) =>
        onChange((draft) => removeColumn(draft, columnIndex)),
    }),
    [onChange],
  );

  const handleImport = (importedDraft: TestFixtureDraft) => {
    setRowSelection({});
    onChange(importedDraft);
  };

  const handleDeleteRows = () => {
    onChange((draft) => removeRows(draft, selectedRowIndexes));
    setRowSelection({});
  };

  return (
    <TestFixtureGrid
      columns={draft.columns}
      rows={draft.rows}
      editing={editing}
      rowSelection={rowSelection}
      onRowSelectionChange={setRowSelection}
      footer={
        <Group px="sm" py="xs" gap="xs">
          {selectedRowIndexes.length > 0 ? (
            <SelectedRowActions
              count={selectedRowIndexes.length}
              onClear={() => setRowSelection({})}
              onDelete={handleDeleteRows}
            />
          ) : (
            <>
              <Button
                size="sm"
                variant="subtle"
                leftSection={<Icon aria-hidden name="add" />}
                onClick={() => onChange(addRow)}
              >
                {t`Add row`}
              </Button>
              <Button
                size="sm"
                variant="subtle"
                leftSection={<Icon aria-hidden name="add" />}
                onClick={() => onChange(addColumn)}
              >
                {t`Add column`}
              </Button>
            </>
          )}
          <TestFixtureImportButton
            knownColumns={draft.columns}
            onImport={handleImport}
          />
        </Group>
      }
    />
  );
}

type SelectedRowActionsProps = {
  count: number;
  onClear: () => void;
  onDelete: () => void;
};

function SelectedRowActions({
  count,
  onClear,
  onDelete,
}: SelectedRowActionsProps) {
  return (
    <>
      <ActionIcon
        size="sm"
        aria-label={t`Clear selection`}
        variant="subtle"
        onClick={onClear}
      >
        <Icon name="close" />
      </ActionIcon>
      <Text fw="bold" aria-live="polite">
        {ngettext(
          msgid`${count} row selected`,
          `${count} rows selected`,
          count,
        )}
      </Text>
      <Button
        size="sm"
        variant="subtle"
        c="feedback-negative"
        leftSection={<Icon aria-hidden name="trash" />}
        onClick={onDelete}
      >
        {t`Delete`}
      </Button>
    </>
  );
}

type TestFixtureImportButtonProps = {
  knownColumns: TestFixtureDraft["columns"];
  onImport: (draft: TestFixtureDraft) => void;
};

function TestFixtureImportButton({
  knownColumns,
  onImport,
}: TestFixtureImportButtonProps) {
  const inputRef = useRef<HTMLInputElement>(null);
  const { sendErrorToast } = useMetadataToasts();

  const handleFileChange = async (event: ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0];
    event.target.value = "";
    if (file === undefined) {
      return;
    }
    const format = getImportFormat(file);
    const text = await file.text();
    const result = parseFixtureFile(text, format, knownColumns);
    trackTestFixtureImported({
      format,
      result: result.draft !== undefined ? "success" : "failure",
    });
    if (result.draft !== undefined) {
      onImport(result.draft);
    } else {
      sendErrorToast(t`Couldn't import ${file.name}: ${result.error}`);
    }
  };

  return (
    <>
      <Tooltip
        label={t`Replace all columns and rows with the contents of a CSV or JSON file.`}
        events={{ hover: true, focus: true, touch: false }}
      >
        <Button
          ml="auto"
          size="sm"
          variant="subtle"
          leftSection={<Icon aria-hidden name="upload" />}
          onClick={() => inputRef.current?.click()}
        >{t`Import CSV or JSON`}</Button>
      </Tooltip>
      <UploadInput
        id={FIXTURE_FILE_INPUT_ID}
        ref={inputRef}
        accept=".csv,.json,text/csv,application/json"
        aria-label={t`Fixture file`}
        onChange={handleFileChange}
      />
    </>
  );
}

function getImportFormat(file: File): TestFixtureImportFormat {
  return file.name.toLowerCase().endsWith(".json") ||
    file.type === "application/json"
    ? "json"
    : "csv";
}
