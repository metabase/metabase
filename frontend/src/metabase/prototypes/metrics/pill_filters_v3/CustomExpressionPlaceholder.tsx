import cx from "classnames";

import { Box, Icon, Text } from "metabase/ui";

import S from "./CustomExpressionPlaceholder.module.css";

/** Prototype only: a static look at the custom expression input. */
export function CustomExpressionPlaceholder() {
  return (
    <Box className={S.box}>
      <Box className={S.modes}>
        <Box className={cx(S.mode, S.active)}>
          <Icon name="sparkles" size={10} />
        </Box>
        <Box className={S.mode}>
          <Icon name="function" size={12} />
        </Box>
      </Box>
      <Text className={S.input} c="text-disabled">
        Ask AI, or type <span className={S.key}>=</span> to write an expression
      </Text>
    </Box>
  );
}
