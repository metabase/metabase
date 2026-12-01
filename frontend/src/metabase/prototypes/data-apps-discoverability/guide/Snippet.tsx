import { CopyButton } from "metabase/common/components/CopyButton";
import { Box, Code } from "metabase/ui";

/** A command or an agent prompt, with a copy button. */
export const Snippet = ({ code }: { code: string }) => (
  <Box pos="relative">
    <Code
      block
      p="md"
      pr="3rem"
      fz="sm"
      lh="1.25rem"
      style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere" }}
    >
      {code}
    </Code>
    <Box pos="absolute" top="0.75rem" right="0.75rem" lh={1}>
      <CopyButton value={code} />
    </Box>
  </Box>
);
