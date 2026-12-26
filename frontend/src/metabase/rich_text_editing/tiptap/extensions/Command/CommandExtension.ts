import { type Editor, Extension, type Range } from "@tiptap/core";
import { PluginKey } from "@tiptap/pm/state";
import Suggestion, { type SuggestionOptions } from "@tiptap/suggestion";

import type { Document } from "metabase-types/api";

import {
  EMBED_CHART_COMMAND,
  applyBlockCommand,
  getCardEmbedContent,
  isBlockCommand,
} from "./blockCommands";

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
          if (
            props.clearQuery &&
            (props.switchToLinkMode || props.switchToEmbedMode)
          ) {
            const startPos = range.from + 1;
            editor
              .chain()
              .focus()
              .deleteRange({ from: startPos, to: range.to })
              .run();
            return;
          }
          if (props.embedItem && props.entityId && props.model) {
            editor
              .chain()
              .focus()
              .deleteRange(range)
              .insertContent(getCardEmbedContent(props.entityId))
              .setTextSelection(range.from + 1)
              .run();

            return;
          }
          if (props.selectItem && props.entityId && props.model) {
            editor
              .chain()
              .focus()
              .deleteRange(range)
              .insertContent({
                type: "smartLink",
                attrs: {
                  entityId: props.entityId,
                  model: props.model,
                },
              })
              .run();
            return;
          }

          if (
            props.command === "linkTo" ||
            props.command === EMBED_CHART_COMMAND
          ) {
            return;
          }

          if (props.command === "metabot") {
            editor
              .chain()
              .focus()
              .deleteRange(range)
              .insertContent({
                type: "metabot",
                attrs: {},
              })
              .run();
            return;
          }

          if (isBlockCommand(props.command)) {
            applyBlockCommand(
              editor.chain().focus().deleteRange(range),
              props.command,
            ).run();
          }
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
