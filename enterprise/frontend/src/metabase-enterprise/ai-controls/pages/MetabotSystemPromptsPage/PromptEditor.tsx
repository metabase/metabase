import { EditorView } from "@codemirror/view";
import { useMemo } from "react";
import { t } from "ttag";

import { CodeEditor } from "metabase/common/components/CodeEditor";

import S from "./PromptEditor.module.css";

type PromptEditorProps = {
  label: string;
  value: string;
  onChange: (value: string) => void;
  onBlur: () => void;
};

export function PromptEditor({
  label,
  value,
  onChange,
  onBlur,
}: PromptEditorProps) {
  const extensions = useMemo(
    () => [
      EditorView.lineWrapping,
      EditorView.contentAttributes.of({ "aria-label": label }),
    ],
    [label],
  );

  return (
    <CodeEditor
      aria-label={label}
      className={S.editor}
      extensions={extensions}
      language="markdown"
      lineNumbers={false}
      onBlur={onBlur}
      onChange={onChange}
      placeholder={getPlaceholder()}
      value={value}
    />
  );
}

const getPlaceholder = () => {
  return (
    t`# Here's a section` +
    "\n" +
    t`1. Do this` +
    "\n" +
    t`2. And this` +
    "\n" +
    t`3. And lastly, this`
  );
};
