import cx from "classnames";
import { type CSSProperties, forwardRef } from "react";
import { createPortal } from "react-dom";

import { Box } from "metabase/ui";

import { AnchorLinkButton } from "./AnchorLinkButton";
import S from "./AnchorLinkMenu.module.css";

/** The id of the block that the menu belongs to. */
export const ANCHOR_LINK_BLOCK_ID_ATTRIBUTE = "data-anchor-block-id";

/** Other UI of the block sets this attribute to keep the menu visible. */
export const ANCHOR_LINK_PINNED_ATTRIBUTE = "data-anchor-pinned";

interface Props {
  blockId: string;
  show: boolean;
  style: CSSProperties;
  url: string;
}

export const AnchorLinkMenu = forwardRef<HTMLDivElement, Props>(
  function AnchorLinkMenu({ blockId, show, style, url }: Props, ref) {
    return createPortal(
      <Box
        className={cx(S.anchorLinkMenu, {
          [S.visible]: show,
        })}
        contentEditable={false}
        data-testid="anchor-link-menu"
        {...{ [ANCHOR_LINK_BLOCK_ID_ATTRIBUTE]: blockId }}
        draggable={false}
        pr="0.75rem"
        ref={ref}
        style={style}
      >
        <AnchorLinkButton url={url} variant="default" />
      </Box>,
      document.body,
    );
  },
);
