import type { VirtualElement } from "@floating-ui/dom";
import { forwardRef, useImperativeHandle } from "react";

type AnchorTargetProps = {
  getRect: () => DOMRect | null;
};

export const AnchorTarget = forwardRef<VirtualElement, AnchorTargetProps>(
  function AnchorTarget({ getRect }, ref) {
    useImperativeHandle(
      ref,
      () => ({ getBoundingClientRect: () => getRect() ?? new DOMRect() }),
      [getRect],
    );
    return null;
  },
);
