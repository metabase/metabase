import { Node, type NodeViewProps, mergeAttributes } from "@tiptap/core";
import {
  NodeViewContent,
  ReactNodeViewRenderer,
  useEditorState,
} from "@tiptap/react";
import { t } from "ttag";

import { ActionIcon, Icon, Menu } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import { createIdAttribute, createProseMirrorPlugin } from "../NodeIds";
import {
  type BlockNodeOptions,
  type BlockShellComponent,
  DefaultBlockShell,
} from "../shared/BlockShell";

import S from "./Callout.module.css";

export const CALLOUT_NODE_NAME = "callout";

export const CALLOUT_VARIANTS = [
  "info",
  "success",
  "warning",
  "error",
] as const;

export type CalloutVariant = (typeof CALLOUT_VARIANTS)[number];

export const DEFAULT_CALLOUT_VARIANT: CalloutVariant = "info";

const VARIANT_ICONS: Record<CalloutVariant, IconName> = {
  info: "info",
  success: "check_filled",
  warning: "warning",
  error: "octagon_alert",
};

const getVariantLabel = (variant: CalloutVariant): string => {
  switch (variant) {
    case "info":
      return t`Info`;
    case "success":
      return t`Success`;
    case "warning":
      return t`Warning`;
    case "error":
      return t`Error`;
  }
};

/** Returns the callout variant for a stored attribute value. An unknown value gives the default variant. */
export const getCalloutVariant = (value: unknown): CalloutVariant =>
  CALLOUT_VARIANTS.find((variant) => variant === value) ??
  DEFAULT_CALLOUT_VARIANT;

export const Callout = Node.create<BlockNodeOptions>({
  name: CALLOUT_NODE_NAME,
  group: "block",
  content: "(paragraph|heading|bulletList|orderedList|blockquote|codeBlock)+",
  defining: true,

  addOptions() {
    return {};
  },

  addAttributes() {
    return {
      variant: {
        default: DEFAULT_CALLOUT_VARIANT,
        parseHTML: (element: HTMLElement) =>
          getCalloutVariant(element.getAttribute("data-variant")),
        renderHTML: (attributes: Record<string, unknown>) => ({
          "data-variant": getCalloutVariant(attributes.variant),
        }),
      },
      ...createIdAttribute(),
    };
  },

  parseHTML() {
    return [{ tag: `div[data-type="${CALLOUT_NODE_NAME}"]` }];
  },

  renderHTML({ HTMLAttributes }) {
    return [
      "div",
      mergeAttributes(HTMLAttributes, { "data-type": CALLOUT_NODE_NAME }),
      0,
    ];
  },

  addNodeView() {
    const { blockShell, editorContext } = this.options;

    return ReactNodeViewRenderer((props: NodeViewProps) => (
      <CalloutNodeView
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

type CalloutNodeViewProps = NodeViewProps & {
  blockShell?: BlockShellComponent;
  hideMenus: boolean;
};

const CalloutNodeView = ({
  node,
  editor,
  getPos,
  updateAttributes,
  blockShell: BlockShell = DefaultBlockShell,
  hideMenus,
}: CalloutNodeViewProps) => {
  const isEditable = useEditorState({
    editor,
    selector: ({ editor }) => editor.isEditable,
  });
  const variant = getCalloutVariant(node.attrs.variant);

  return (
    <BlockShell
      node={node}
      editor={editor}
      getPos={getPos}
      hideMenus={hideMenus}
    >
      <div
        className={S.callout}
        data-variant={variant}
        data-testid="document-callout"
      >
        <div className={S.iconContainer} contentEditable={false}>
          {isEditable ? (
            <Menu position="bottom-start">
              <Menu.Target>
                <ActionIcon
                  variant="subtle"
                  size="sm"
                  aria-label={t`Change callout type`}
                >
                  <Icon className={S.icon} name={VARIANT_ICONS[variant]} />
                </ActionIcon>
              </Menu.Target>
              <Menu.Dropdown>
                {CALLOUT_VARIANTS.map((option) => (
                  <Menu.Item
                    key={option}
                    leftSection={<Icon name={VARIANT_ICONS[option]} />}
                    aria-selected={option === variant}
                    onClick={() => updateAttributes({ variant: option })}
                  >
                    {getVariantLabel(option)}
                  </Menu.Item>
                ))}
              </Menu.Dropdown>
            </Menu>
          ) : (
            <Icon
              className={S.icon}
              name={VARIANT_ICONS[variant]}
              aria-label={getVariantLabel(variant)}
            />
          )}
        </div>
        <NodeViewContent className={S.content} />
      </div>
    </BlockShell>
  );
};
