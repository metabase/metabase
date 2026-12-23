import { Node, type NodeViewProps, mergeAttributes } from "@tiptap/core";
import { ReactNodeViewRenderer, useEditorState } from "@tiptap/react";
import cx from "classnames";
import type { MouseEvent } from "react";
import { t } from "ttag";
import _ from "underscore";

import { useSelector } from "metabase/redux";
import { useEditorHost } from "metabase/rich_text_editing/tiptap/EditorHost";
import { documentWithAnchor } from "metabase/urls";

import { expandCollapsibleSectionsAround } from "../CollapsibleSection/CollapsibleSection";
import { createIdAttribute, createProseMirrorPlugin } from "../NodeIds";
import {
  type BlockNodeOptions,
  type BlockShellComponent,
  DefaultBlockShell,
} from "../shared/BlockShell";

import S from "./TableOfContents.module.css";
import { type TableOfContentsEntry, getTableOfContentsEntries } from "./utils";

export const TABLE_OF_CONTENTS_NODE_NAME = "tableOfContents";

const INDENT_REM = 1.25;

/** A block that lists the headings of the document as links to them. */
export const TableOfContents = Node.create<BlockNodeOptions>({
  name: TABLE_OF_CONTENTS_NODE_NAME,
  group: "block",
  atom: true,
  selectable: true,
  draggable: false,

  addOptions() {
    return {};
  },

  addAttributes() {
    return {
      ...createIdAttribute(),
    };
  },

  parseHTML() {
    return [{ tag: `div[data-type="${TABLE_OF_CONTENTS_NODE_NAME}"]` }];
  },

  renderHTML({ HTMLAttributes }) {
    return [
      "div",
      mergeAttributes(HTMLAttributes, {
        "data-type": TABLE_OF_CONTENTS_NODE_NAME,
      }),
    ];
  },

  addNodeView() {
    const { blockShell, editorContext } = this.options;

    return ReactNodeViewRenderer((props: NodeViewProps) => (
      <TableOfContentsNodeView
        {...props}
        blockShell={blockShell}
        hideMenus={editorContext === "comments"}
      />
    ));
  },

  addProseMirrorPlugins() {
    return [createProseMirrorPlugin(this.name)];
  },
});

type TableOfContentsNodeViewProps = NodeViewProps & {
  blockShell?: BlockShellComponent;
  hideMenus: boolean;
};

const TableOfContentsNodeView = ({
  node,
  editor,
  getPos,
  selected,
  blockShell: BlockShell = DefaultBlockShell,
  hideMenus,
}: TableOfContentsNodeViewProps) => {
  const host = useEditorHost();
  const document = useSelector(host.selectors.getCurrentDocument);
  const { entries, isEditable } = useEditorState({
    editor,
    selector: ({ editor }) => ({
      entries: getTableOfContentsEntries(editor.state.doc),
      isEditable: editor.isEditable,
    }),
    equalityFn: _.isEqual,
  });

  const getHref = ({ id }: TableOfContentsEntry) => {
    if (id === null) {
      return undefined;
    }
    return document ? documentWithAnchor(document, id) : `#${id}`;
  };

  const handleClick = (event: MouseEvent, entry: TableOfContentsEntry) => {
    // A click with a modifier key opens the link in a new tab or window.
    if (event.metaKey || event.ctrlKey || event.shiftKey) {
      return;
    }
    event.preventDefault();
    const heading = editor.view.nodeDOM(entry.pos);
    if (!(heading instanceof HTMLElement)) {
      return;
    }
    expandCollapsibleSectionsAround(heading);
    // A section that was collapsed must render its content before the browser can scroll to it.
    requestAnimationFrame(() => {
      heading.scrollIntoView({ behavior: "smooth", block: "start" });
    });
  };

  return (
    <BlockShell
      node={node}
      editor={editor}
      getPos={getPos}
      hideMenus={hideMenus}
    >
      <nav
        className={cx(S.tableOfContents, { [S.selected]: selected })}
        aria-label={t`Table of contents`}
        contentEditable={false}
        data-testid="document-table-of-contents"
      >
        <div className={S.title}>{t`Table of contents`}</div>
        {entries.length === 0 ? (
          <span className={S.placeholder}>
            {isEditable
              ? t`Headings that you add to this document show up here.`
              : t`This document has no headings.`}
          </span>
        ) : (
          <div className={S.list} role="list">
            {entries.map((entry) => (
              <div
                key={entry.id ?? entry.pos}
                role="listitem"
                className={cx(S.item, { [S.topLevel]: entry.depth === 0 })}
                style={{ paddingLeft: `${entry.depth * INDENT_REM}rem` }}
              >
                <a
                  className={S.link}
                  href={getHref(entry)}
                  onClick={(event) => handleClick(event, entry)}
                >
                  {entry.text}
                </a>
              </div>
            ))}
          </div>
        )}
      </nav>
    </BlockShell>
  );
};
