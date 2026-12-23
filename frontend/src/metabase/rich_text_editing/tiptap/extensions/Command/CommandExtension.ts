import {
  type Editor,
  Extension,
  type Range,
  findParentNode,
} from "@tiptap/core";
import { PluginKey, TextSelection } from "@tiptap/pm/state";
import Suggestion, { type SuggestionOptions } from "@tiptap/suggestion";

import type { Document } from "metabase-types/api";

import { setSectionExpanded } from "../CollapsibleSection/expanded-sections";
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
              .insertContent(
                wrapCardEmbed({
                  type: "cardEmbed",
                  attrs: {
                    id: props.entityId,
                  },
                }),
              )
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

          if (props.command === "linkTo" || props.command === "embedQuestion") {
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

          switch (props.command) {
            case "heading1":
              editor
                .chain()
                .focus()
                .deleteRange(range)
                .toggleHeading({ level: 1 })
                .run();
              break;
            case "heading2":
              editor
                .chain()
                .focus()
                .deleteRange(range)
                .toggleHeading({ level: 2 })
                .run();
              break;
            case "heading3":
              editor
                .chain()
                .focus()
                .deleteRange(range)
                .toggleHeading({ level: 3 })
                .run();
              break;
            case "bulletList":
              editor
                .chain()
                .focus()
                .deleteRange(range)
                .toggleBulletList()
                .run();
              break;
            case "orderedList":
              editor
                .chain()
                .focus()
                .deleteRange(range)
                .toggleOrderedList()
                .run();
              break;
            case "blockquote":
              editor
                .chain()
                .focus()
                .deleteRange(range)
                .toggleBlockquote()
                .run();
              break;
            case "codeBlock":
              editor.chain().focus().deleteRange(range).toggleCodeBlock().run();
              break;
            case "callout":
              editor
                .chain()
                .focus()
                .deleteRange(range)
                .insertContent({
                  type: "callout",
                  content: [{ type: "paragraph" }],
                })
                .run();
              break;
            case "collapsibleSection":
              editor
                .chain()
                .focus()
                .deleteRange(range)
                .insertContent({
                  type: "collapsibleSection",
                  content: [
                    { type: "collapsibleSummary" },
                    { type: "paragraph" },
                  ],
                })
                // The cursor is in the content after the insertion. The user writes the summary first.
                .command(({ tr }) => {
                  const section = findParentNode(
                    (node) => node.type.name === "collapsibleSection",
                  )(tr.selection);
                  if (section) {
                    const sectionId: unknown = section.node.attrs._id;
                    if (typeof sectionId === "string") {
                      // The user who adds a section fills it in next.
                      setSectionExpanded(sectionId, true);
                    }
                    tr.setSelection(
                      TextSelection.create(tr.doc, section.pos + 2),
                    );
                  }
                  return true;
                })
                .run();
              break;
            case "tableOfContents":
              editor
                .chain()
                .focus()
                .deleteRange(range)
                // The paragraph gives the cursor a place after the block, which has no text.
                .insertContent([
                  { type: "tableOfContents" },
                  { type: "paragraph" },
                ])
                .run();
              break;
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
