import { useViewportSize } from "@mantine/hooks";
import type { ReactNode } from "react";
import { ResizableBox } from "react-resizable";

import { Box } from "metabase/ui";

import S from "../PushChangesPage.module.css";

const DEFAULT_WIDTH = 352;
const MIN_WIDTH = 256;
const MAX_WIDTH = 640;

type TreePaneProps = {
  children: ReactNode;
};

/** The side panel with the tree of changes. Dragging its right border resizes it, up to half of the window. */
export function TreePane({ children }: TreePaneProps) {
  const { width: viewportWidth } = useViewportSize();
  const maxWidth = Math.max(MIN_WIDTH, Math.min(MAX_WIDTH, viewportWidth / 2));

  return (
    <ResizableBox
      className={S.treePane}
      width={DEFAULT_WIDTH}
      minConstraints={[MIN_WIDTH, 0]}
      maxConstraints={[maxWidth, 0]}
      axis="x"
      resizeHandles={["e"]}
      handle={<Box className={S.resizeHandle} />}
    >
      {children}
    </ResizableBox>
  );
}
