import { t } from "ttag";

import { useDocsUrl } from "metabase/common/hooks";
import { Group, Icon, ScrollArea, Stack, Text } from "metabase/ui";
import type { SdkReact18Host } from "metabase-types/api";

export const useSdkReact18DocsUrl = () =>
  useDocsUrl("embedding/sdk/introduction", {
    anchor: "modular-embedding-sdk-prerequisites",
  });

interface SdkReact18WarningBodyProps {
  hosts: SdkReact18Host[];
}

export function SdkReact18WarningBody({ hosts }: SdkReact18WarningBodyProps) {
  return (
    <>
      <Text lh="1.5rem">
        {t`Metabase 66 removes support for React 18, and Metabase 67 requires React 19.2 or later. Before upgrading, update these apps:`}
      </Text>
      <ScrollArea.Autosize mah="10rem">
        <Stack gap="xs" component="ul" m={0} p={0}>
          {hosts.map(({ id, host }) => (
            <Group key={id} component="li" gap="sm" wrap="nowrap">
              <Icon name="globe" c="text-secondary" aria-hidden />
              <Text lh="1.5rem">{host ?? t`Unknown host app`}</Text>
            </Group>
          ))}
        </Stack>
      </ScrollArea.Autosize>
      <Text lh="1.5rem">
        {t`If an app uses the Next.js App Router, it needs Next.js 16, because earlier versions bundle their own React canary.`}
      </Text>
    </>
  );
}
