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
  return (
    <Box bg="background_page-secondary" py="sm" mih={96} aria-label={label}>
      <CodeEditor
        value={value}
        language="sql"
        placeholder={placeholder}
        onChange={onChange}
      />
    </Box>
  );
}
