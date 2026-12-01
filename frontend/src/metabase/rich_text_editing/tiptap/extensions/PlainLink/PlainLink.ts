/* eslint-disable @typescript-eslint/no-unsafe-argument -- FIXME: any-typed values */
import {
  InputRule,
  PasteRule,
  markInputRule,
  markPasteRule,
} from "@tiptap/core";
import { Link } from "@tiptap/extension-link";
import type { MarkType, Node as ProseMirrorNode } from "@tiptap/pm/model";
import { Plugin, PluginKey } from "@tiptap/pm/state";
import cx from "classnames";

import CS from "metabase/css/core/index.css";
import { processUrl } from "metabase/rich_text_editing/tiptap/utils/processUrl";
import { checkNotNull } from "metabase/utils/types";

import S from "./PlainLink.module.css";

// Adapted from https://github.com/ueberdosis/tiptap/discussions/1865#discussioncomment-2568739

/**
 * The input regex for Markdown links with title support, and multiple quotation marks (required
 * in case the `Typography` extension is being included).
 *
 * @see https://stephenweiss.dev/regex-markdown-link
 */
const inputRegex =
  /(?:^|\s)\[([^\]]*)?\]\(([A-Za-z0-9:/. ]+)(?:["“](.+)["”])?\)$/;

/**
 * The paste regex for Markdown links with title support, and multiple quotation marks (required
 * in case the `Typography` extension is being included).
 *
 * @see https://stephenweiss.dev/regex-markdown-link
 */
const pasteRegex =
  /(?:^|\s)\[([^\]]*)?\]\(([A-Za-z0-9:/. ]+)(?:["“](.+)["”])?\)/g;

/**
 * Input rule built specifically for the `Link` extension, which ignores the auto-linked URL in
 * parentheses (e.g., `(https://doist.dev)`).
 *
 * @see https://github.com/ueberdosis/tiptap/discussions/1865
 */
function linkInputRule(config: Parameters<typeof markInputRule>[0]) {
  const defaultMarkInputRule = markInputRule(config);

  return new InputRule({
    find: config.find,
    handler: (props) => {
      const { tr } = props.state;

      defaultMarkInputRule.handler(props);
      tr.setMeta("preventAutolink", true);
    },
  });
}

/**
 * Paste rule built specifically for the `Link` extension, which ignores the auto-linked URL in
 * parentheses (e.g., `(https://doist.dev)`).
 *
 * @see https://github.com/ueberdosis/tiptap/discussions/1865
 */
function linkPasteRule(config: Parameters<typeof markPasteRule>[0]) {
  const defaultMarkInputRule = markPasteRule(config);

  return new PasteRule({
    find: config.find,
    handler: (props) => {
      const { tr } = props.state;

      defaultMarkInputRule.handler(props);
      tr.setMeta("preventAutolink", true);
    },
  });
}

function getReplacedLink(
  doc: ProseMirrorNode,
  from: number,
  to: number,
  type: MarkType,
) {
  const link = type.isInSet(doc.resolve(from).nodeAfter?.marks ?? []);
  if (from === to || !link) {
    return undefined;
  }
  let isCovered = true;
  doc.nodesBetween(from, to, (node) => {
    if (node.isInline && !link.isInSet(node.marks)) {
      isCovered = false;
    }
  });
  return isCovered ? link : undefined;
}

/**
 * Custom extension that extends the built-in `Link` extension to add additional input and paste
 * rules for converting the Markdown link syntax [Doist](https://doist.com) into links. This
 * extension also adds support for the `title` attribute.
 */
export const PlainLink = Link.extend({
  // Typing after a link (e.g. hitting space) should not be linked - https://github.com/ueberdosis/tiptap/issues/2571#issuecomment-1712057913
  inclusive: false,
}).extend({
  addOptions() {
    const base = checkNotNull(this.parent?.());
    return {
      ...base,
      HTMLAttributes: {
        ...base.HTMLAttributes,
        class: cx(CS.link, S.plainLink, base.HTMLAttributes.class),
      },
    };
  },

  parseHTML() {
    return [
      {
        tag: "a[href]:not([data-type='smart-link'])",
        getAttrs: (element) => {
          if (typeof element === "string") {
            return false;
          }
          // Don't parse smart-link elements as plain links
          if (element.getAttribute("data-type") === "smart-link") {
            return false;
          }
          return null;
        },
      },
    ];
  },

  addProseMirrorPlugins() {
    const type = this.type;
    return [
      ...(this.parent?.() ?? []),
      new Plugin({
        key: new PluginKey("plainLinkTextReplacement"),
        props: {
          handleTextInput(view, from, to, text, getDefaultTr) {
            const link = getReplacedLink(view.state.doc, from, to, type);
            if (!link) {
              return false;
            }
            view.dispatch(
              getDefaultTr().addMark(from, from + text.length, link),
            );
            return true;
          },
        },
      }),
    ];
  },

  addInputRules() {
    return [
      linkInputRule({
        find: inputRegex,
        type: this.type,

        // We need to use `pop()` to remove the last capture groups from the match to
        // satisfy Tiptap's `markPasteRule` expectation of having the content as the last
        // capture group in the match (this makes the attribute order important)
        getAttributes(match) {
          return {
            title: match.pop()?.trim(),
            href: processUrl(match.pop()?.trim() ?? ""),
          };
        },
      }),
    ];
  },
  addPasteRules() {
    return [
      linkPasteRule({
        find: pasteRegex,
        type: this.type,

        // We need to use `pop()` to remove the last capture groups from the match to
        // satisfy Tiptap's `markInputRule` expectation of having the content as the last
        // capture group in the match (this makes the attribute order important)
        getAttributes(match) {
          return {
            title: match.pop()?.trim(),
            href: processUrl(match.pop()?.trim() ?? ""),
          };
        },
      }),
    ];
  },
});
