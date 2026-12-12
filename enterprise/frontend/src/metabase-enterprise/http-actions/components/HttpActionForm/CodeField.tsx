import { EditorView } from "@codemirror/view";
import { useMemo } from "react";

import { CodeEditor } from "metabase/common/components/CodeEditor";
import { Card } from "metabase/ui";

import { graphqlLanguage } from "./graphql-language";

type CodeFieldProps = {
  value: string;
  /** The editor's accessible name. */
  label: string;
  /** How `value` is highlighted: `text` isn't. */
  language: "json" | "graphql" | "text";
};

const EDITOR_LANGUAGES = {
  json: "json",
  graphql: graphqlLanguage,
  text: undefined,
} as const;

/** A read-only code editor of `value`. */
export function CodeField({ value, label, language }: CodeFieldProps) {
  const editorExtensions = useMemo(
    () => [
      EditorView.theme({ "&": { minHeight: "8rem" } }),
      EditorView.contentAttributes.of({ "aria-label": label }),
    ],
    [label],
  );
  return (
    <Card p={0} shadow="none" withBorder>
      <CodeEditor
        value={value}
        // the content attribute labels the editable element, this one the editor as a whole
        aria-label={label}
        language={EDITOR_LANGUAGES[language]}
        extensions={editorExtensions}
        readOnly
      />
    </Card>
  );
}
