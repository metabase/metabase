import { EditorView } from "@codemirror/view";
import { useMemo } from "react";

import { CodeEditor } from "metabase/common/components/CodeEditor";
import { Box } from "metabase/ui";

type DataTestSqlEditorProps = {
  label: string;
  value: string;
  placeholder?: string;
  onChange: (sql: string) => void;
};

export function DataTestSqlEditor({
  label,
  value,
  placeholder,
  onChange,
}: DataTestSqlEditorProps) {
  const extensions = useMemo(
    () => [EditorView.contentAttributes.of({ "aria-label": label })],
    [label],
  );

  return (
    <Box bg="background_page-secondary" py="sm" mih={96}>
      <CodeEditor
        aria-label={label}
        value={value}
        language="sql"
        placeholder={placeholder}
        extensions={extensions}
        onChange={onChange}
      />
    </Box>
  );
}
