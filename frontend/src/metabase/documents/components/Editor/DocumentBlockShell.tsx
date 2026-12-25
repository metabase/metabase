/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import { NodeViewWrapper } from "@tiptap/react";
import cx from "classnames";

import S from "metabase/rich_text_editing/tiptap/extensions/extensions.module.css";
import type { BlockShellProps } from "metabase/rich_text_editing/tiptap/extensions/shared/BlockShell";

import { useBlockMenus } from "../../hooks/use-block-menus";

import { CommentsMenu } from "./CommentsMenu";

/**
 * Document-specific block shell injected into the editor's block node views.
 * Wraps the block content and adds the comment menu driven by the document's
 * comment state.
 */
export const DocumentBlockShell = ({
  node,
  editor,
  getPos,
  hideMenus,
  children,
}: BlockShellProps) => {
  const {
    _id,
    isOpen,
    isHovered,
    hovered,
    setHovered,
    unresolvedCommentsCount,
    document,
    shouldShowMenus,
    setReferenceElement,
    commentsRefs,
    commentsFloatingStyles,
  } = useBlockMenus({ node, editor, getPos, shouldHideMenus: hideMenus });

  return (
    <>
      <NodeViewWrapper
        aria-expanded={isOpen}
        className={cx(S.root, {
          [S.open]: isOpen || isHovered,
        })}
        data-node-id={_id}
        ref={setReferenceElement}
        onMouseOver={() => setHovered(true)}
        onMouseOut={() => setHovered(false)}
      >
        {children}
      </NodeViewWrapper>

      {shouldShowMenus && document && (
        <CommentsMenu
          active={isOpen}
          childTargetId={_id}
          ref={commentsRefs.setFloating}
          show={isOpen || hovered}
          style={commentsFloatingStyles}
          unresolvedCommentsCount={unresolvedCommentsCount}
        />
      )}
    </>
  );
};
