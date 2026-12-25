import { useSelector } from "metabase/redux";
import { useEditorHost } from "metabase/rich_text_editing/tiptap/EditorHost";
import { documentWithAnchor } from "metabase/urls";
import { isWithinIframe } from "metabase/utils/iframe";

import { useBlockGutter } from "../BlockGutter";

import { AnchorLinkButton } from "./AnchorLinkButton";

/** The "Copy link" action of the block gutter. Only a heading with text has it. */
export function BlockAnchorLink() {
  const { editor, block } = useBlockGutter();
  const host = useEditorHost();
  const document = useSelector(host.selectors.getCurrentDocument);

  const node = editor.state.doc.nodeAt(block.pos);
  const blockId: unknown = node?.attrs._id;
  if (
    !document ||
    node?.type.name !== "heading" ||
    typeof blockId !== "string" ||
    node.textContent.trim().length === 0 ||
    isWithinIframe()
  ) {
    return null;
  }

  return <AnchorLinkButton url={documentWithAnchor(document, blockId)} />;
}
