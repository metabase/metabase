import {
  type Editor,
  Node,
  type NodeViewProps,
  mergeAttributes,
} from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import { TextSelection } from "@tiptap/pm/state";
import {
  NodeViewContent,
  ReactNodeViewRenderer,
  useEditorState,
} from "@tiptap/react";
import cx from "classnames";
import { useCallback, useEffect, useRef, useState } from "react";
import { t } from "ttag";

import { useEditorHost } from "metabase/rich_text_editing/tiptap/EditorHost";
import { Icon, UnstyledButton } from "metabase/ui";

import {
  ID_ATTRIBUTE_NAME,
  createIdAttribute,
  createProseMirrorPlugin,
} from "../NodeIds";
import {
  type BlockNodeOptions,
  type BlockShellComponent,
  DefaultBlockShell,
} from "../shared/BlockShell";

import S from "./CollapsibleSection.module.css";
import { setSectionExpanded, useIsSectionExpanded } from "./expanded-sections";

export const COLLAPSIBLE_SECTION_NODE_NAME = "collapsibleSection";
export const COLLAPSIBLE_SUMMARY_NODE_NAME = "collapsibleSummary";

const EXPAND_EVENT_NAME = "metabase:expand-collapsible-section";

/**
 * Expands, for the current user only, each collapsed section that contains `element`.
 * The document does not change.
 */
export const expandCollapsibleSectionsAround = (element: Element) => {
  element.dispatchEvent(new CustomEvent(EXPAND_EVENT_NAME, { bubbles: true }));
};

/** The line of a collapsible section that stays visible when the section is collapsed. */
export const CollapsibleSummary = Node.create({
  name: COLLAPSIBLE_SUMMARY_NODE_NAME,
  content: "inline*",
  defining: true,
  selectable: false,

  parseHTML() {
    return [{ tag: `div[data-type="${COLLAPSIBLE_SUMMARY_NODE_NAME}"]` }];
  },

  renderHTML({ HTMLAttributes }) {
    return [
      "div",
      mergeAttributes(HTMLAttributes, {
        "data-type": COLLAPSIBLE_SUMMARY_NODE_NAME,
        "data-placeholder": t`Section title`,
        class: S.summary,
      }),
      0,
    ];
  },
});

const isEmptyTextblock = (node: ProseMirrorNode) =>
  node.isTextblock && node.content.size === 0;

const getSummarySelection = (editor: Editor) => {
  const { $from, $to } = editor.state.selection;
  const isInSummary =
    $from.parent.type.name === COLLAPSIBLE_SUMMARY_NODE_NAME &&
    $from.sameParent($to);
  return isInSummary ? { $from } : null;
};

/**
 * A summary line with content below it that the reader can show or hide.
 * A section is collapsed until the user expands it. The browser of the user
 * keeps that choice, and the document does not hold it.
 */
export const CollapsibleSection = Node.create<BlockNodeOptions>({
  name: COLLAPSIBLE_SECTION_NODE_NAME,
  group: "block",
  content: `${COLLAPSIBLE_SUMMARY_NODE_NAME} block+`,
  defining: true,

  addOptions() {
    return {};
  },

  addAttributes() {
    return {
      ...createIdAttribute(),
    };
  },

  parseHTML() {
    return [{ tag: `div[data-type="${COLLAPSIBLE_SECTION_NODE_NAME}"]` }];
  },

  renderHTML({ HTMLAttributes }) {
    return [
      "div",
      mergeAttributes(HTMLAttributes, {
        "data-type": COLLAPSIBLE_SECTION_NODE_NAME,
      }),
      0,
    ];
  },

  addNodeView() {
    const { blockShell, editorContext } = this.options;

    return ReactNodeViewRenderer((props: NodeViewProps) => (
      <CollapsibleSectionNodeView
        {...props}
        blockShell={blockShell}
        hideMenus={editorContext === "comments"}
      />
    ));
  },

  addKeyboardShortcuts() {
    return {
      // The default command would split the summary in two, which the section cannot hold.
      Enter: ({ editor }) => {
        if (!getSummarySelection(editor)) {
          return false;
        }
        return editor
          .chain()
          .command(({ tr, state }) => {
            tr.deleteSelection();
            const { $from } = tr.selection;
            const bodyStart = $from.after();
            tr.insert(bodyStart, state.schema.nodes.paragraph.create());
            tr.setSelection(TextSelection.create(tr.doc, bodyStart + 1));
            return true;
          })
          .scrollIntoView()
          .run();
      },

      // The default command would try to join the summary with the block before the section.
      Backspace: ({ editor }) => {
        const summarySelection = getSummarySelection(editor);
        if (
          !summarySelection ||
          !editor.state.selection.empty ||
          summarySelection.$from.parentOffset !== 0
        ) {
          return false;
        }
        const { $from } = summarySelection;
        const sectionDepth = $from.depth - 1;
        const section = $from.node(sectionDepth);
        const sectionPos = $from.before(sectionDepth);

        return editor
          .chain()
          .command(({ tr, state }) => {
            const body: ProseMirrorNode[] = [];
            section.forEach((child, _offset, index) => {
              if (index > 0) {
                body.push(child);
              }
            });
            const isBodyEmpty = body.length === 1 && isEmptyTextblock(body[0]);
            const paragraph = state.schema.nodes.paragraph.create(
              null,
              $from.parent.content,
            );
            tr.replaceWith(
              sectionPos,
              sectionPos + section.nodeSize,
              isBodyEmpty ? [paragraph] : [paragraph, ...body],
            );
            tr.setSelection(TextSelection.create(tr.doc, sectionPos + 1));
            return true;
          })
          .run();
      },
    };
  },

  addProseMirrorPlugins() {
    return [createProseMirrorPlugin(this.name)];
  },
});

type CollapsibleSectionNodeViewProps = NodeViewProps & {
  blockShell?: BlockShellComponent;
  hideMenus: boolean;
};

const CollapsibleSectionNodeView = ({
  node,
  editor,
  getPos,
  blockShell: BlockShell = DefaultBlockShell,
  hideMenus,
}: CollapsibleSectionNodeViewProps) => {
  const host = useEditorHost();
  const isPrinting = host.useIsPrinting();
  const isEditable = useEditorState({
    editor,
    selector: ({ editor }) => editor.isEditable,
  });
  const rootRef = useRef<HTMLDivElement>(null);

  const sectionId: unknown = node.attrs[ID_ATTRIBUTE_NAME];
  const hasSectionId = typeof sectionId === "string";
  const isStoredExpanded = useIsSectionExpanded(hasSectionId ? sectionId : "");
  // A section without an id cannot have a stored state.
  const [isLocallyExpanded, setIsLocallyExpanded] = useState(false);
  const isOpen =
    isPrinting || (hasSectionId ? isStoredExpanded : isLocallyExpanded);

  const setIsExpanded = useCallback(
    (isExpanded: boolean) => {
      if (typeof sectionId === "string") {
        setSectionExpanded(sectionId, isExpanded);
      } else {
        setIsLocallyExpanded(isExpanded);
      }
    },
    [sectionId],
  );

  useEffect(() => {
    const root = rootRef.current;
    if (!root) {
      return;
    }
    const handleExpand = () => setIsExpanded(true);
    root.addEventListener(EXPAND_EVENT_NAME, handleExpand);
    return () => root.removeEventListener(EXPAND_EVENT_NAME, handleExpand);
  }, [setIsExpanded]);

  // A cursor in hidden content would let the user type text that they cannot see.
  useEffect(() => {
    if (isOpen) {
      return;
    }
    const handleSelectionUpdate = () => {
      const bodyRange = getBodyRange(editor, getPos());
      const { head } = editor.state.selection;
      if (bodyRange && head > bodyRange.from && head < bodyRange.to) {
        setIsExpanded(true);
      }
    };
    editor.on("selectionUpdate", handleSelectionUpdate);
    return () => {
      editor.off("selectionUpdate", handleSelectionUpdate);
    };
  }, [editor, getPos, isOpen, setIsExpanded]);

  const handleToggle = () => {
    const isNextOpen = !isOpen;
    if (isEditable && !isNextOpen) {
      moveSelectionOutOfBody(editor, getPos());
    }
    setIsExpanded(isNextOpen);
  };

  return (
    <BlockShell
      node={node}
      editor={editor}
      getPos={getPos}
      hideMenus={hideMenus}
    >
      <div
        ref={rootRef}
        className={cx(S.section, { [S.closed]: !isOpen })}
        data-open={isOpen}
        data-testid="document-collapsible-section"
      >
        <UnstyledButton
          className={S.toggle}
          contentEditable={false}
          aria-expanded={isOpen}
          aria-label={isOpen ? t`Collapse section` : t`Expand section`}
          // Keeps the focus and the selection in the editor.
          onMouseDown={(event) => event.preventDefault()}
          onClick={handleToggle}
        >
          <Icon name={isOpen ? "chevrondown" : "chevronright"} size={12} />
        </UnstyledButton>
        <NodeViewContent className={S.content} />
      </div>
    </BlockShell>
  );
};

/** The positions between which the hidden content of the section at `pos` lies. */
const getBodyRange = (editor: Editor, pos: number | undefined) => {
  if (pos === undefined) {
    return null;
  }
  const section = editor.state.doc.nodeAt(pos);
  const summary = section?.firstChild;
  if (!section || !summary) {
    return null;
  }
  return { from: pos + 1 + summary.nodeSize, to: pos + section.nodeSize };
};

const moveSelectionOutOfBody = (editor: Editor, pos: number | undefined) => {
  const bodyRange = getBodyRange(editor, pos);
  const { from, to } = editor.state.selection;
  if (bodyRange && to > bodyRange.from && from < bodyRange.to) {
    // The position before the closing token of the summary.
    editor.commands.setTextSelection(bodyRange.from - 1);
  }
};
