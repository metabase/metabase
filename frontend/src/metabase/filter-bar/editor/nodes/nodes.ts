import {
  type AnyExtension,
  type JSONContent,
  Node,
  type NodeConfig,
  type NodeViewRenderer,
} from "@tiptap/core";
import Document from "@tiptap/extension-document";
import Text from "@tiptap/extension-text";
import type { Node as PmNode, Schema } from "@tiptap/pm/model";

import type { ConnectorToken, PillToken } from "../../model";
import type {
  ColumnPart,
  DraftPart,
  OperatorPart,
  ValuesPart,
} from "../draft/types";

import type { DraftNode, NodeName } from "./types";

const ATOM: Partial<NodeConfig> = {
  group: "inline",
  inline: true,
  atom: true,
  selectable: true,
  // A stub: the real views are added in components/FilterBar/extensions.tsx,
  // but tiptap still calls this in some cases (e.g. when EditorContent
  // unmounts) and throws without it.
  renderHTML: () => ["span"],
};

const createAtom = (type: NodeName, config: Partial<NodeConfig> = {}) =>
  Node.create({ ...ATOM, ...config, name: type });

const partAttributes = () => ({ part: { default: null, rendered: false } });
const tokenAttributes = () => ({ token: { default: null, rendered: false } });

export type NodeViews = Partial<
  Record<
    | "pill"
    | "connector"
    | "then"
    | "draft"
    | "column"
    | "operator"
    | "value"
    | "rangeAnd",
    NodeViewRenderer
  >
>;

type NodesOptions = {
  inputClassName?: string;
  nodeViews?: NodeViews;
};

const withView = (node: Node, view: NodeViewRenderer | undefined) =>
  view ? node.extend({ addNodeView: () => view }) : node;

export const createNodesDefinitions = ({
  inputClassName,
  nodeViews = {},
}: NodesOptions = {}): AnyExtension[] => [
  Document.extend({ content: "inline*" }),
  Text,
  withView(
    createAtom("pill", { addAttributes: tokenAttributes }),
    nodeViews.pill,
  ),
  withView(
    createAtom("connector", { addAttributes: tokenAttributes }),
    nodeViews.connector,
  ),
  withView(createAtom("then", { selectable: false }), nodeViews.then),
  withView(
    Node.create({
      name: "draft",
      group: "inline",
      inline: true,
      content: "(draftPart | draftInput)+",
      selectable: false,
      addAttributes: () => ({
        pill: { default: null, rendered: false },
        originTreeIndex: { default: null, rendered: false },
      }),
      renderHTML: () => ["span", 0],
    }),
    nodeViews.draft,
  ),
  Node.create({
    name: "draftInput",
    inline: true,
    content: "text*",
    selectable: false,
    addAttributes: partAttributes,
    renderHTML: () => ["span", { class: inputClassName }, 0],
  }),
  withView(
    createAtom("column", {
      group: "draftPart",
      selectable: false,
      addAttributes: partAttributes,
    }),
    nodeViews.column,
  ),
  withView(
    createAtom("operator", {
      group: "draftPart",
      selectable: false,
      addAttributes: partAttributes,
    }),
    nodeViews.operator,
  ),
  withView(
    createAtom("value", {
      group: "draftPart",
      selectable: false,
      addAttributes: partAttributes,
    }),
    nodeViews.value,
  ),
  withView(
    createAtom("rangeAnd", { group: "draftPart", selectable: false }),
    nodeViews.rangeAnd,
  ),
];

export const rangeAndContent = (): JSONContent => ({ type: "rangeAnd" });

export const valueContent = (part: ValuesPart): JSONContent => ({
  type: "value",
  attrs: { part },
});

export const columnContent = (part: ColumnPart): JSONContent => ({
  type: "column",
  attrs: { part },
});

export const operatorContent = (part: OperatorPart): JSONContent => ({
  type: "operator",
  attrs: { part },
});

export const pillContent = <F>(token: PillToken<F>): JSONContent => ({
  type: "pill",
  attrs: { token },
});

export const connectorContent = (token: ConnectorToken): JSONContent => ({
  type: "connector",
  attrs: { token },
});

export const thenContent = (): JSONContent => ({ type: "then" });

const draftContent = <F>(
  content: JSONContent[],
  editedPill: PillToken<F> | null = null,
  originTreeIndex: number | null = null,
): JSONContent => ({
  type: "draft",
  attrs: { pill: editedPill, originTreeIndex },
  content,
});

export const inputContent = (
  part: DraftPart | null = null,
  text = "",
): JSONContent => ({
  type: "draftInput",
  attrs: { part },
  content: text !== "" ? [{ type: "text", text }] : [],
});

export const draftNode = <F>(
  schema: Schema<any, any>,
  content: JSONContent[],
  editedPill: PillToken<F> | null = null,
  originTreeIndex: number | null = null,
): DraftNode =>
  // We know draftContent produces a DraftNode
  schema.nodeFromJSON(
    draftContent(content, editedPill, originTreeIndex),
  ) as DraftNode;

const DRAFT_PART_TYPES = ["column", "operator", "values"];

const isDraftPart = (value: unknown): value is DraftPart =>
  typeof value === "object" &&
  value !== null &&
  "type" in value &&
  DRAFT_PART_TYPES.some((type) => type === value.type);

export const getDraftPart = (node: PmNode) => {
  const value: unknown = node.attrs.part;
  return isDraftPart(value) ? value : null;
};

const isPillTokenValue = <F>(value: unknown): value is PillToken<F> =>
  typeof value === "object" &&
  value !== null &&
  "type" in value &&
  value.type === "pill";

const CONNECTOR_TYPES = ["and", "or", "open", "close"];

const isConnectorTokenValue = (value: unknown): value is ConnectorToken =>
  typeof value === "object" &&
  value !== null &&
  "type" in value &&
  CONNECTOR_TYPES.some((type) => type === value.type);

export const getConnectorToken = (node: PmNode): ConnectorToken | null => {
  const value: unknown = node.attrs.token;
  return isConnectorTokenValue(value) ? value : null;
};

export const getPillToken = <F>(pill: PmNode): PillToken<F> | null => {
  const value: unknown = pill.attrs.token;
  return isPillTokenValue<F>(value) ? value : null;
};

export const getEditedPill = <F>(draft: PmNode): PillToken<F> | null => {
  const value: unknown = draft.attrs.pill;
  return isPillTokenValue<F>(value) ? value : null;
};
