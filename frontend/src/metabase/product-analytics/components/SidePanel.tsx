import { type ReactNode, useState } from "react";

import { Group, Paper, Title } from "metabase/ui";

import { PanelCloseButton } from "./PanelCloseButton";
import { ResizeHandle } from "./ResizeHandle";
import S from "./SidePanel.module.css";

const MIN_WIDTH = 240;
const DEFAULT_WIDTH = 360;

type SidePanelProps = {
  title: string;
  /** Shown in place of the title, which still names the region. */
  header?: ReactNode;
  /** The edge that faces the result, which drags to set the panel's width. */
  resizeEdge: "left" | "right";
  maxWidth: number;
  onClose: () => void;
  children: ReactNode;
};

/**
 * A panel beside the result: a region named by its title, with a close button
 * and its content below. Its width can be dragged.
 */
export const SidePanel = ({
  title,
  header,
  resizeEdge,
  maxWidth,
  onClose,
  children,
}: SidePanelProps) => {
  const [width, setWidth] = useState(DEFAULT_WIDTH);

  return (
    <Paper
      className={S.root}
      component="section"
      aria-label={title}
      data-resize-edge={resizeEdge}
      withBorder
      radius="md"
      style={{ width }}
    >
      <ResizeHandle
        className={S.handle}
        edge={resizeEdge}
        getWidth={() => width}
        minWidth={MIN_WIDTH}
        maxWidth={maxWidth}
        onResize={setWidth}
      />
      <Group justify="space-between" wrap="nowrap" px="xl" pt="lg">
        {header ?? <Title order={4}>{title}</Title>}
        <PanelCloseButton onClose={onClose} />
      </Group>
      {children}
    </Paper>
  );
};
