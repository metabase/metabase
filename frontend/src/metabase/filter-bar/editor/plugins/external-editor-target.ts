import { Extension } from "@tiptap/core";
import {
  type EditorState,
  Plugin,
  PluginKey,
  type Transaction,
} from "@tiptap/pm/state";
import { Decoration, DecorationSet } from "@tiptap/pm/view";

export type ExternalEditorTarget = {
  pos: number;
  /** The filter of the edited pill; none for a new filter */
  filter?: unknown;
  /** The tree at `pos`; a new filter can go to the end of another tree */
  treeIndex: number;
  isLost: boolean;
};

const TARGET_KEY = new PluginKey<ExternalEditorTarget | null>(
  "filterBarExternalEditorTarget",
);
/** Set on a transaction that replaces the whole document with the host's value */
export const DOCUMENT_REPLACED_META = "filterBarDocumentReplaced";
const TARGET_SPEC = Symbol("filter-bar-external-editor-target");

type TargetMeta = { target: ExternalEditorTarget | null };

const isTargetMeta = (value: unknown): value is TargetMeta =>
  typeof value === "object" && value !== null && "target" in value;

const mapTarget = (
  target: ExternalEditorTarget,
  transaction: Transaction,
): ExternalEditorTarget => {
  if (transaction.getMeta(DOCUMENT_REPLACED_META)) {
    return { ...target, isLost: true };
  }
  const isEdit = target.filter !== undefined;
  // an edited pill starts at `pos`, so content inserted there goes before it
  const result = transaction.mapping.mapResult(target.pos, isEdit ? 1 : -1);
  const isDeleted = isEdit ? result.deletedAfter : result.deleted;
  return {
    ...target,
    pos: result.pos,
    isLost: target.isLost || isDeleted,
  };
};

const getDecorations = (state: EditorState) => {
  const target = TARGET_KEY.getState(state);
  const node =
    target && target.filter !== undefined && !target.isLost
      ? state.doc.nodeAt(target.pos)
      : null;
  if (!target || !node) {
    return DecorationSet.empty;
  }
  return DecorationSet.create(state.doc, [
    Decoration.node(target.pos, target.pos + node.nodeSize, {}, TARGET_SPEC),
  ]);
};

/** Follows where the filter of the open external editor goes, and marks the pill it edits */
export const createExternalEditorTarget = () =>
  Extension.create({
    name: "externalEditorTarget",
    addProseMirrorPlugins: () => [
      new Plugin<ExternalEditorTarget | null>({
        key: TARGET_KEY,
        state: {
          init: () => null,
          apply: (transaction, target) => {
            const meta: unknown = transaction.getMeta(TARGET_KEY);
            if (isTargetMeta(meta)) {
              return meta.target;
            }
            return target && transaction.docChanged
              ? mapTarget(target, transaction)
              : target;
          },
        },
        props: { decorations: getDecorations },
      }),
    ],
  });

export const setExternalEditorTarget = (
  transaction: Transaction,
  target: ExternalEditorTarget | null,
): Transaction => {
  const meta: TargetMeta = { target };
  return transaction.setMeta(TARGET_KEY, meta);
};

export const getExternalEditorTarget = (state: EditorState) =>
  TARGET_KEY.getState(state) ?? null;

export const hasExternalEditorTargetDecoration = (
  decorations: readonly Decoration[],
) => decorations.some((decoration) => decoration.spec === TARGET_SPEC);
