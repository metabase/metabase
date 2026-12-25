/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import { useMergedRef } from "@mantine/hooks";
import { createDocument } from "@tiptap/core";
import Image from "@tiptap/extension-image";
import { Placeholder } from "@tiptap/extension-placeholder";
import type { JSONContent, Editor as TiptapEditor } from "@tiptap/react";
import { EditorContent, useEditor } from "@tiptap/react";
import cx from "classnames";
import React, { useEffect, useMemo, useState } from "react";
import { useLatest, usePrevious } from "react-use";
import { t } from "ttag";

import { DND_IGNORE_CLASS_NAME } from "metabase/common/components/dnd";
import { getMentionsCache } from "metabase/documents/selectors";
import { isMetabotBlock } from "metabase/documents/utils/editorNodeUtils";
import { getMentionsCacheKey } from "metabase/documents/utils/mentionsUtils";
import {
  MetabotNode,
  type PromptSerializer,
} from "metabase/metabot/components/editor-extensions/MetabotEmbed";
import { MetabotMentionExtension } from "metabase/metabot/components/editor-extensions/MetabotMention/MetabotMentionExtension";
import { MetabotMentionSuggestion } from "metabase/metabot/components/editor-extensions/MetabotMention/MetabotSuggestion";
import { useDispatch, useSelector, useStore } from "metabase/redux";
import type { State } from "metabase/redux/store";
import type { CardEmbedRef } from "metabase/redux/store/documents";
import { EditorBubbleMenu } from "metabase/rich_text_editing/tiptap/components/EditorBubbleMenu/EditorBubbleMenu";
import { CommandExtension } from "metabase/rich_text_editing/tiptap/extensions/Command/CommandExtension";
import { CustomStarterKit } from "metabase/rich_text_editing/tiptap/extensions/CustomStarterKit/CustomStarterKit";
import { DisableMetabotSidebar } from "metabase/rich_text_editing/tiptap/extensions/DisableMetabotSidebar";
import { FlexContainer } from "metabase/rich_text_editing/tiptap/extensions/FlexContainer/FlexContainer";
import { HandleEditorDrop } from "metabase/rich_text_editing/tiptap/extensions/HandleEditorDrop/HandleEditorDrop";
import { LinkHoverMenu } from "metabase/rich_text_editing/tiptap/extensions/LinkHoverMenu/LinkHoverMenu";
import { MentionExtension } from "metabase/rich_text_editing/tiptap/extensions/Mention/MentionExtension";
import { MentionSuggestion } from "metabase/rich_text_editing/tiptap/extensions/Mention/MentionSuggestion";
import { PlainLink } from "metabase/rich_text_editing/tiptap/extensions/PlainLink/PlainLink";
import { ResizeNode } from "metabase/rich_text_editing/tiptap/extensions/ResizeNode/ResizeNode";
import { SmartLink } from "metabase/rich_text_editing/tiptap/extensions/SmartLink/SmartLinkNode";
import { SupportingText } from "metabase/rich_text_editing/tiptap/extensions/SupportingText/SupportingText";
import { DROP_ZONE_COLOR } from "metabase/rich_text_editing/tiptap/extensions/shared/constants";
import { createSuggestionRenderer } from "metabase/rich_text_editing/tiptap/extensions/suggestionRenderer";
import { getSetting } from "metabase/settings";
import { Box, Center, Loader } from "metabase/ui";

import { CardEmbed } from "../editor-extensions/CardEmbed/CardEmbedNode";

import { BlockAnchorLink } from "./AnchorLinkMenu";
import { BlockGutter } from "./BlockGutter";
import { BlockInsertMenu } from "./BlockInsertMenu";
import { DocumentBlockShell } from "./DocumentBlockShell";
import { DocumentCommandSuggestion } from "./DocumentCommandSuggestion";
import {
  type DocumentEditorHost,
  DocumentEditorHostProvider,
} from "./DocumentEditorHost";
import DropCursorS from "./DropCursor.module.css";
import S from "./Editor.module.css";
import { createChartPasteExtension } from "./chart-paste-extension";
import { useCardEmbedsTracking, useQuestionSelection } from "./hooks";

const BUBBLE_MENU_DISALLOWED_NODES: string[] = [
  CardEmbed.name,
  MetabotNode.name,
  SmartLink.name,
  Image.name,
];

const BUBBLE_MENU_DISALLOWED_FULLY_SELECTED_NODES: string[] = [
  SupportingText.name,
];

const getMetabotPromptSerializer =
  (getState: () => State): PromptSerializer =>
  (node) => {
    const payload: ReturnType<PromptSerializer> = { instructions: "" };
    return node.content.content.reduce((acc, child) => {
      // Serialize @ mentions in the metabot prompt
      if (child.type.name === SmartLink.name) {
        const { model, entityId } = child.attrs;
        const key = getMentionsCacheKey({ model, entityId });
        const value = getMentionsCache(getState())[key];
        if (!value) {
          return acc;
        }
        acc.instructions += `[${value.name}](${key})`;
        if (!acc.references) {
          acc.references = {};
        }
        acc.references[key] = value.name;
      } else {
        acc.instructions += child.textContent;
      }
      return acc;
    }, payload);
  };

export interface EditorProps {
  onEditorReady?: (editor: TiptapEditor) => void;
  onCardEmbedsChange?: (refs: CardEmbedRef[]) => void;
  initialContent?: JSONContent | null;
  onChange?: (content: JSONContent) => void;
  onQuestionSelect?: (
    cardId: number | null,
    embedIndex?: number | null,
  ) => void;
  editable?: boolean;
  isLoading?: boolean;
  /** Ref to the editor container for external access (e.g., anchor scrolling) */
  editorContainerRef?: React.RefObject<HTMLDivElement | null>;
  hostOverride?: Partial<DocumentEditorHost>;
  placeholder?: string;
  /**
   * Shows a "+" button in the left gutter of the hovered block, which adds a
   * block. The host must have about 4rem of free space to the left of the content.
   */
  withBlockInsertMenu?: boolean;
}

export const Editor: React.FC<EditorProps> = React.memo(
  ({
    onEditorReady,
    onCardEmbedsChange,
    initialContent,
    onChange,
    editable = true,
    onQuestionSelect,
    isLoading = false,
    editorContainerRef,
    hostOverride,
    placeholder,
    withBlockInsertMenu = false,
  }) => {
    const siteUrl = useSelector((state) => getSetting(state, "site-url"));
    const { getState } = useStore();
    const dispatch = useDispatch();

    const extensions = useMemo(
      () => [
        CustomStarterKit.configure({
          dropcursor: {
            color: DROP_ZONE_COLOR,
            width: 2,
            class: DropCursorS.dropCursor,
          },
          blockShell: DocumentBlockShell,
        }),
        Image.configure({
          inline: false,
          HTMLAttributes: {
            class: S.img,
          },
        }),
        SmartLink.configure({
          HTMLAttributes: {
            class: "smart-link",
          },
          siteUrl,
        }),
        PlainLink.configure({
          defaultProtocol: "https",
        }),
        Placeholder.configure({
          placeholder:
            placeholder ??
            t`Start writing, type "/" to list commands, or "@" to mention an item...`,
        }),
        CardEmbed,
        FlexContainer,
        SupportingText,
        MentionExtension.configure({
          suggestion: {
            allow: ({ state }) => !isMetabotBlock(state),
            render: createSuggestionRenderer(MentionSuggestion),
          },
        }),
        CommandExtension.configure({
          suggestion: {
            allow: ({ state }) => !isMetabotBlock(state),
            render: createSuggestionRenderer(DocumentCommandSuggestion),
          },
        }),
        MetabotNode.configure({
          serializePrompt: getMetabotPromptSerializer(getState),
        }),
        DisableMetabotSidebar,
        MetabotMentionExtension.configure({
          suggestion: {
            allow: ({ state }) => isMetabotBlock(state),
            render: createSuggestionRenderer(MetabotMentionSuggestion),
          },
        }),
        ResizeNode,
        HandleEditorDrop,
        createChartPasteExtension(dispatch),
      ],
      [siteUrl, getState, dispatch, placeholder],
    );

    const editor = useEditor(
      {
        extensions,
        content: initialContent || "",
        autofocus: false,
        editable,
        immediatelyRender: false,
        onUpdate: ({ editor }) => {
          if (onChange) {
            const currentContent = editor.getJSON();
            onChange(currentContent);
          }
        },
      },
      [],
    );

    // Handle content updates when initialContent changes
    const previousContentRef = useLatest(usePrevious(initialContent));
    useEffect(() => {
      const previousContent = previousContentRef.current;
      if (editor && initialContent !== undefined) {
        // Use Promise.resolve() to avoid flushSync warning
        Promise.resolve().then(() => {
          // After a save the server sends back what the editor already shows.
          // Setting it again would add an undo step that changes nothing.
          const nextDoc = createDocument(initialContent || "", editor.schema);
          if (editor.state.doc.eq(nextDoc)) {
            return;
          }
          editor
            .chain()
            .setMeta("addToHistory", previousContent != null)
            .setContent(initialContent || "")
            .run();
        });
      }
    }, [editor, initialContent, previousContentRef]);

    // Notify parent when editor is ready
    useEffect(() => {
      if (editor && onEditorReady) {
        onEditorReady(editor);
      }
    }, [editor, onEditorReady]);

    // Update editor editable state
    useEffect(() => {
      if (editor) {
        editor.setEditable(editable);
      }
    }, [editor, editable]);

    const [contentElement, setContentElement] = useState<HTMLDivElement | null>(
      null,
    );
    const contentRef = useMergedRef(editorContainerRef, setContentElement);

    useCardEmbedsTracking(editor, onCardEmbedsChange);
    useQuestionSelection(editor, onQuestionSelect);

    if (!editor) {
      return null;
    }

    if (isLoading) {
      return (
        <Box className={cx(S.editor, DND_IGNORE_CLASS_NAME)}>
          <Center flex={1}>
            <Loader data-testid="editor-loader" />
          </Center>
        </Box>
      );
    }

    return (
      <DocumentEditorHostProvider hostOverride={hostOverride}>
        <Box className={cx(S.editor, DND_IGNORE_CLASS_NAME)}>
          <Box
            className={S.editorContent}
            ref={contentRef}
            onClick={(e) => {
              // Focus editor when clicking on empty space
              const target = e.target;
              if (!(target instanceof HTMLElement)) {
                return;
              }

              if (
                target.classList.contains(S.editorContent) ||
                target.classList.contains("ProseMirror")
              ) {
                const clickY = e.clientY;
                const proseMirrorElement = target.querySelector(".ProseMirror");

                if (proseMirrorElement) {
                  const proseMirrorRect =
                    proseMirrorElement.getBoundingClientRect();
                  const isClickBelowContent = clickY > proseMirrorRect.bottom;

                  if (isClickBelowContent) {
                    // Only move to end if clicking below the actual content
                    editor.commands.focus("end");
                  } else {
                    // Just focus without changing cursor position for clicks in padding areas
                    editor.commands.focus();
                  }
                } else {
                  // Fallback: just focus without position change
                  editor.commands.focus();
                }
              }
            }}
          >
            <EditorContent data-testid="document-content" editor={editor} />

            {editable && (
              <EditorBubbleMenu
                editor={editor}
                disallowedNodes={BUBBLE_MENU_DISALLOWED_NODES}
                disallowedFullySelectedNodes={
                  BUBBLE_MENU_DISALLOWED_FULLY_SELECTED_NODES
                }
              />
            )}
            <BlockGutter editor={editor} container={contentElement}>
              {editable && withBlockInsertMenu && <BlockInsertMenu />}
              <BlockAnchorLink />
            </BlockGutter>
            <Box pos="absolute" top={0} left={0} w="100%">
              <Box className={S.editorContentInner} pos="relative">
                <LinkHoverMenu editor={editor} editable={editable} />
              </Box>
            </Box>
          </Box>
        </Box>
      </DocumentEditorHostProvider>
    );
  },
);

Editor.displayName = "Editor";
