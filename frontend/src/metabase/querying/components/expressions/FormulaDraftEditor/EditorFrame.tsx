import type { ComponentPropsWithoutRef } from "react";

import { Box, type BoxProps } from "metabase/ui";

import S from "./FormulaDraftEditor.module.css";

type EditorFrameProps = BoxProps & ComponentPropsWithoutRef<"div">;

export function EditorFrame(props: EditorFrameProps) {
  return (
    <Box className={S.frame} mt="sm" bg="background_page-primary" {...props} />
  );
}
