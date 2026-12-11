import cx from "classnames";
import type { ComponentPropsWithoutRef } from "react";

import { Box, type BoxProps } from "metabase/ui";

import S from "./FormulaDraftEditor.module.css";

export type EditorFrameVariant = "inline" | "popover";

type EditorFrameProps = BoxProps &
  ComponentPropsWithoutRef<"div"> & {
    variant?: EditorFrameVariant;
  };

export function EditorFrame({
  variant = "inline",
  className,
  ...props
}: EditorFrameProps) {
  const isInline = variant === "inline";
  return (
    <Box
      className={cx(isInline ? S.frame : S.popoverFrame, className)}
      mt={isInline ? "sm" : undefined}
      bg="background_page-primary"
      {...props}
    />
  );
}
