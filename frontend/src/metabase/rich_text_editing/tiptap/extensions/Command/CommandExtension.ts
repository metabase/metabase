import {
  type ChainedCommands,
  type Editor,
  Extension,
  type Range,
} from "@tiptap/core";
import { PluginKey } from "@tiptap/pm/state";
import Suggestion, { type SuggestionOptions } from "@tiptap/suggestion";

import type { Document } from "metabase-types/api";

import { wrapCardEmbed } from "../shared/layout";

export interface CommandOptions {
  suggestion: Partial<SuggestionOptions>;
}

export interface CommandProps {
  command?: string;
  clearQuery?: boolean;
  switchToLinkMode?: boolean;
  switchToEmbedMode?: boolean;
  selectItem?: boolean;
  embedItem?: boolean;
  entityId?: number | string;
  model?: string;
  label?: string;
  href?: string;
  document?: Document | null;
}

const FORMATTING_COMMANDS = new Map<
  string,
  (chain: ChainedCommands) => ChainedCommands
>([
  ["heading1", (chain) => chain.toggleHeading({ level: 1 })],
  ["heading2", (chain) => chain.toggleHeading({ level: 2 })],
  ["heading3", (chain) => chain.toggleHeading({ level: 3 })],
  ["bulletList", (chain) => chain.toggleBulletList()],
  ["orderedList", (chain) => chain.toggleOrderedList()],
  ["blockquote", (chain) => chain.toggleBlockquote()],
  ["codeBlock", (chain) => chain.toggleCodeBlock()],
]);

/**
 * Adds the steps of a command of the "/" menu to `chain`. `range` is the text
 * that the command replaces: the "/" and the query typed after it.
 * Returns `null` when the command does not change the document.
 */
export function chainCommand(
  chain: ChainedCommands,
  range: Range,
  props: CommandProps,
): ChainedCommands | null {
  if (props.clearQuery && (props.switchToLinkMode || props.switchToEmbedMode)) {
    return chain.deleteRange({ from: range.from + 1, to: range.to });
  }

  if (props.embedItem && props.entityId && props.model) {
    return chain
      .deleteRange(range)
      .insertContent(
        wrapCardEmbed({
          type: "cardEmbed",
          attrs: {
            id: props.entityId,
          },
        }),
      )
      .setTextSelection(range.from + 1);
  }

  if (props.selectItem && props.entityId && props.model) {
    return chain.deleteRange(range).insertContent({
      type: "smartLink",
      attrs: {
        entityId: props.entityId,
        model: props.model,
      },
    });
  }

  if (props.command === "metabot") {
    return chain.deleteRange(range).insertContent({
      type: "metabot",
      attrs: {},
    });
  }

  const format =
    props.command === undefined
      ? undefined
      : FORMATTING_COMMANDS.get(props.command);

  return format ? format(chain.deleteRange(range)) : null;
}

export type BlockInsertSide = "before" | "after";

/**
 * Runs a command of the "/" menu in a new block next to the top-level block
 * at `blockPos`, as one undo step. An empty paragraph at `blockPos` is used
 * as the new block. Returns `false` when the document did not change.
 */
export function runCommandInNewBlock({
  editor,
  blockPos,
  side,
  props,
}: {
  editor: Editor;
  blockPos: number;
  side: BlockInsertSide;
  props: CommandProps;
}): boolean {
  const block = editor.state.doc.nodeAt(blockPos);
  if (!block) {
    return false;
  }

  const isEmptyParagraph =
    block.type.name === "paragraph" && block.content.size === 0;
  const paragraphPos =
    isEmptyParagraph || side === "before"
      ? blockPos
      : blockPos + block.nodeSize;
  const cursorPos = paragraphPos + 1;

  const chain = editor.chain().focus();
  if (!isEmptyParagraph) {
    chain.insertContentAt(paragraphPos, { type: "paragraph" });
  }

  return (
    chainCommand(
      chain.setTextSelection(cursorPos),
      { from: cursorPos, to: cursorPos },
      props,
    )?.run() ?? false
  );
}

export const CommandPluginKey = new PluginKey("command");

export const CommandExtension = Extension.create<CommandOptions>({
  name: "command",

  addOptions() {
    return {
      suggestion: {
        char: "/",
        pluginKey: CommandPluginKey,
        allowSpaces: true,
        items: ({ query: _query }: { query: string }) => [],
        command: ({
          editor,
          range,
          props,
        }: {
          editor: Editor;
          range: Range;
          props: CommandProps;
        }) => {
          chainCommand(editor.chain().focus(), range, props)?.run();
        },
        selectItem: ({
          editor,
          range,
          props,
        }: {
          editor: Editor;
          range: Range;
          props: CommandProps;
        }) => {
          if (props.entityId && props.model) {
            editor
              .chain()
              .focus()
              .deleteRange(range)
              .insertContent({
                type: "smartLink",
                attrs: {
                  entityId: props.entityId,
                  model: props.model,
                  label: props.label,
                  href: props.href,
                },
              })
              .run();
          }
        },
      },
    };
  },

  addProseMirrorPlugins() {
    return [
      Suggestion({
        editor: this.editor,
        ...this.options.suggestion,
      }),
    ];
  },
});
