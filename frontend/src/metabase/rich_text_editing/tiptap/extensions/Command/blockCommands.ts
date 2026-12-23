import type { ChainedCommands, Editor, JSONContent } from "@tiptap/core";
import { TextSelection } from "@tiptap/pm/state";
import { match } from "ts-pattern";

import { wrapCardEmbed } from "../shared/layout";

export const BLOCK_COMMANDS = [
  "heading1",
  "heading2",
  "heading3",
  "bulletList",
  "orderedList",
  "blockquote",
  "codeBlock",
] as const;

export type BlockCommand = (typeof BLOCK_COMMANDS)[number];

export const EMBED_CHART_COMMAND = "embedQuestion";

export function isBlockCommand(
  command: string | undefined,
): command is BlockCommand {
  return BLOCK_COMMANDS.some((blockCommand) => blockCommand === command);
}

/** Adds the step that turns the block at the selection into the block of `command`. */
export function applyBlockCommand(
  chain: ChainedCommands,
  command: BlockCommand,
): ChainedCommands {
  return match(command)
    .with("heading1", () => chain.toggleHeading({ level: 1 }))
    .with("heading2", () => chain.toggleHeading({ level: 2 }))
    .with("heading3", () => chain.toggleHeading({ level: 3 }))
    .with("bulletList", () => chain.toggleBulletList())
    .with("orderedList", () => chain.toggleOrderedList())
    .with("blockquote", () => chain.toggleBlockquote())
    .with("codeBlock", () => chain.toggleCodeBlock())
    .exhaustive();
}

export function getCardEmbedContent(cardId: number | string): JSONContent {
  return wrapCardEmbed({ type: "cardEmbed", attrs: { id: cardId } });
}

const EMPTY_PARAGRAPH: JSONContent = { type: "paragraph" };

function hasEmptyLastParagraph(editor: Editor): boolean {
  const lastBlock = editor.state.doc.lastChild;
  return lastBlock?.type.name === "paragraph" && lastBlock.content.size === 0;
}

function selectLastParagraph(chain: ChainedCommands): ChainedCommands {
  return chain.command(({ tr, dispatch }) => {
    if (dispatch) {
      tr.setSelection(TextSelection.create(tr.doc, tr.doc.content.size - 1));
    }
    return true;
  });
}

/**
 * Adds the block of `command` as the last block of the document and puts the
 * cursor in it. An empty last paragraph becomes the new block, so that no
 * blank line stays above it. The change is one undo step.
 */
export function appendBlock(editor: Editor, command: BlockCommand): boolean {
  const chain = hasEmptyLastParagraph(editor)
    ? editor.chain().focus()
    : editor
        .chain()
        .focus()
        .insertContentAt(editor.state.doc.content.size, EMPTY_PARAGRAPH);

  return applyBlockCommand(selectLastParagraph(chain), command)
    .scrollIntoView()
    .run();
}

/**
 * Adds an empty Metabot block as the last block of the document and puts the
 * cursor in it. An empty last paragraph becomes the new block. The change is
 * one undo step.
 */
export function appendMetabotBlock(editor: Editor): boolean {
  const { doc } = editor.state;
  const from =
    hasEmptyLastParagraph(editor) && doc.lastChild
      ? doc.content.size - doc.lastChild.nodeSize
      : doc.content.size;

  return editor
    .chain()
    .focus()
    .insertContentAt(
      { from, to: doc.content.size },
      { type: "metabot", attrs: {} },
    )
    .setTextSelection(from + 1)
    .scrollIntoView()
    .run();
}

/**
 * Adds a chart as the last block of the document, with one empty paragraph
 * after it that gets the cursor. The change is one undo step.
 */
export function appendCardEmbed(
  editor: Editor,
  cardId: number | string,
): boolean {
  const { doc } = editor.state;
  const cardEmbed = getCardEmbedContent(cardId);
  const chain =
    hasEmptyLastParagraph(editor) && doc.lastChild
      ? editor
          .chain()
          .focus()
          .insertContentAt(doc.content.size - doc.lastChild.nodeSize, cardEmbed)
      : editor
          .chain()
          .focus()
          .insertContentAt(doc.content.size, [cardEmbed, EMPTY_PARAGRAPH]);

  return selectLastParagraph(chain).scrollIntoView().run();
}
