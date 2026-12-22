import { StreamLanguage, syntaxHighlighting } from "@codemirror/language";
import { yaml } from "@codemirror/legacy-modes/mode/yaml";
import { MergeView, unifiedMergeView } from "@codemirror/merge";
import { EditorState, type Extension } from "@codemirror/state";
import { EditorView, lineNumbers } from "@codemirror/view";
import cx from "classnames";
import { useEffect, useRef } from "react";

import EditorS from "metabase/common/components/CodeMirror/CodeMirror.module.css";
import { metabaseSyntaxHighlighting } from "metabase/ui/syntax";
import { getCspNonce } from "metabase/utils/csp";

import type { YamlDiffLayout } from "../types";

import S from "./YamlDiff.module.css";

const COLLAPSE_UNCHANGED = { margin: 3, minSize: 4 };

type YamlDiffProps = {
  before: string;
  after: string;
  layout: YamlDiffLayout;
};

function getReadOnlyExtensions(): Extension[] {
  const nonce = getCspNonce();
  return [
    ...(nonce ? [EditorView.cspNonce.of(nonce)] : []),
    EditorState.readOnly.of(true),
    EditorView.editable.of(false),
    EditorView.lineWrapping,
    lineNumbers(),
    StreamLanguage.define(yaml),
    syntaxHighlighting(metabaseSyntaxHighlighting),
    EditorView.theme({
      "&": {
        fontSize: "12px",
        fontFamily: "var(--mb-default-monospace-font-family)",
      },
      ".cm-content": {
        fontFamily: "var(--mb-default-monospace-font-family)",
      },
    }),
  ];
}

/**
 * A read-only diff of two YAML documents, side by side or in one column, with the unchanged lines collapsed.
 */
export function YamlDiff({ before, after, layout }: YamlDiffProps) {
  const containerRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const parent = containerRef.current;
    if (parent == null) {
      return;
    }

    if (layout === "split") {
      const view = new MergeView({
        a: { doc: before, extensions: getReadOnlyExtensions() },
        b: { doc: after, extensions: getReadOnlyExtensions() },
        parent,
        gutter: true,
        highlightChanges: true,
        collapseUnchanged: COLLAPSE_UNCHANGED,
      });
      return () => view.destroy();
    }

    const view = new EditorView({
      parent,
      state: EditorState.create({
        doc: after,
        extensions: [
          ...getReadOnlyExtensions(),
          unifiedMergeView({
            original: before,
            mergeControls: false,
            gutter: true,
            collapseUnchanged: COLLAPSE_UNCHANGED,
          }),
        ],
      }),
    });
    return () => view.destroy();
  }, [before, after, layout]);

  return (
    <div
      ref={containerRef}
      className={cx(EditorS.editor, S.diff)}
      data-testid="yaml-diff"
    />
  );
}
